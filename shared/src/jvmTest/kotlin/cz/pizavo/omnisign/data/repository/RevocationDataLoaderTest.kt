package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.repository.RawHttpServer.Companion.drip
import cz.pizavo.omnisign.data.repository.RawHttpServer.Companion.send
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.bouncycastle.asn1.DERUTF8String
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * Verifies that [RevocationDataLoader] does not let a server that is gone hold up an operation: how
 * long it waits for a connection, that it asks a server that accepted none only once, that it goes on
 * asking every other server, that behind a proxy all this holds for the proxy, and that LDAP and FTP
 * downloads end at the timeout too. The tests after them verify that no answer holds up an operation for
 * longer than its [RevocationDownloadBudget] allows, whichever part of it a server stretches ([RawHttpServer]).
 * The last ones send requests through the sources of the verifiers [DssServiceFactory] builds.
 *
 * Two kinds of server stand for one that is gone: a port nothing listens on, which refuses a
 * connection, and [withFullServer], which leaves it unanswered on most systems. A skipped request is
 * told from one that was sent and failed by its message, and by the connections a [SilentServer]
 * counts that has taken over the port meanwhile.
 */
class RevocationDataLoaderTest : FunSpec({

	val crl = byteArrayOf(1, 2, 3)
	val ocspContentTypes = CopyOnWriteArrayList<String>()
	val redirects = CopyOnWriteArrayList<String>()
	val askedAsProxy = CopyOnWriteArrayList<String>()
	val connections = CopyOnWriteArrayList<InetSocketAddress>()
	val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
		createContext("/ca.crl") { exchange ->
			connections += exchange.remoteAddress
			exchange.sendResponseHeaders(200, crl.size.toLong())
			exchange.responseBody.use { it.write(crl) }
		}
		createContext("/large.crl") { exchange ->
			val piece = ByteArray(1_000_000) { ' '.code.toByte() }
			exchange.sendResponseHeaders(200, LARGE_BYTES.toLong())
			exchange.responseBody.use { body -> repeat(LARGE_BYTES / piece.size) { body.write(piece) } }
		}
		createContext("/accents") { exchange ->
			val answer = DERUTF8String("a" + "\u0301".repeat(1_000)).encoded
			exchange.sendResponseHeaders(200, answer.size.toLong())
			exchange.responseBody.use { it.write(answer) }
		}
		createContext("/ocsp") { exchange ->
			ocspContentTypes += exchange.requestHeaders.getFirst("Content-Type")
			exchange.sendResponseHeaders(404, -1)
			exchange.close()
		}
		createContext("/moved/") { exchange ->
			val port = exchange.requestURI.path.substringAfterLast('/')
			redirects += port
			exchange.responseHeaders.add("Location", "http://$LOOPBACK:$port/ca.crl")
			exchange.sendResponseHeaders(302, -1)
			exchange.close()
		}
		createContext("/moved-here") { exchange ->
			connections += exchange.remoteAddress
			val body = ByteArray(20_000) { ' '.code.toByte() }
			exchange.responseHeaders.add("Location", "/ca.crl")
			exchange.sendResponseHeaders(302, body.size.toLong())
			exchange.responseBody.use { it.write(body) }
		}
		createContext("/gone/") { exchange ->
			askedAsProxy += "${exchange.requestURI}"
			exchange.sendResponseHeaders(504, -1)
			exchange.close()
		}
		start()
	}
	val base = "http://$LOOPBACK:${server.address.port}"
	afterSpec { server.stop(0) }

	/** Each verifier built to trust [issuer] and to check revocation, by a name for the clues. */
	fun verifiers(issuer: CertificateToken): Map<String, CommonCertificateVerifier> {
		val anchors = listOf(DataLoaderTimeoutTest.trustAnchor(issuer))
		val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))
		val config = ResolvedConfig(
			hashAlgorithm = HashAlgorithm.SHA256,
			encryptionAlgorithm = null,
			signatureLevel = SignatureLevel.PADES_BASELINE_B,
			timestampServer = null,
			ocsp = OcspConfig(timeout = TIMEOUT_MILLIS),
			crl = CrlConfig(timeout = TIMEOUT_MILLIS),
			validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
		)
		return mapOf(
			"signing" to factory.buildSigningCertificateVerifier(config, anchors).verifier,
			"extension" to factory.buildExtendCertificateVerifier(config, anchors).verifier,
			"validation" to factory.buildValidationCertificateVerifier(config, anchors).verifier,
		)
	}

	test("an answer larger than the 20 MB DSS itself takes in is read to its end") {
		val whole = RevocationDataLoader(TIMEOUT_MILLIS).get("$base/large.crl")

		whole.size shouldBe LARGE_BYTES
	}

	test("connecting gets at most five seconds of a longer timeout, and all of a shorter one") {
		val patient = RevocationDataLoader(30_000)

		patient.timeoutConnection shouldBe 5_000
		patient.timeoutResponse shouldBe 30_000
		patient.timeoutSocket shouldBe 30_000
		RevocationDataLoader(1_234).timeoutConnection shouldBe 1_234
	}

	REQUESTS.forEach { (name, send) ->
		test("$name is not sent again to a server that refused the connection, even when it is back") {
			val port = unusedPort()
			val loader = RevocationDataLoader(TIMEOUT_MILLIS)
			failureOf { loader.send(port) } shouldNotContain SKIPPED

			SilentServer(port).use { back ->
				failureOf { loader.send(port) } shouldContain SKIPPED
				back.accepted shouldBe 0
			}
		}

		test("$name is not sent again to a server that left the connection unanswered") {
			withFullServer { port ->
				val loader = RevocationDataLoader(TIMEOUT_MILLIS)

				failureOf { loader.send(port) } shouldNotContain SKIPPED
				failureOf { loader.send(port) } shouldContain SKIPPED
			}
		}

		test("$name is sent again to a server that accepted the connection and did not answer in time") {
			SilentServer().use { silent ->
				val port = silent.url.substringAfterLast(':').toInt()
				val loader = RevocationDataLoader(TIMEOUT_MILLIS)

				repeat(2) { failureOf { loader.send(port) } shouldNotContain SKIPPED }
				eventually(ACCEPT_GRACE) { silent.accepted shouldBe 2 }
			}
		}
	}

	test("an answer that takes longer to work with than the document may ends the operation") {
		listOf<(RevocationDataLoader) -> ByteArray>(
			{ it.get("$base/accents") },
			{ it.post("$base/accents", byteArrayOf(1)) },
		).forEach { ask ->
			/** Ask with [left] before the time is used up. */
			fun ask(left: Duration) =
				DocumentWork(DocumentWorkLimits(left), WorkClock()).run { ask(RevocationDataLoader(TIMEOUT_MILLIS)) }

			ask(left = 11.milliseconds) shouldBe ask(RevocationDataLoader(TIMEOUT_MILLIS))
			shouldThrow<DocumentTooCostlyError> { ask(left = 10.milliseconds) }
		}
	}

	test("a server whose name does not resolve is not looked up again") {
		val loader = RevocationDataLoader(TIMEOUT_MILLIS)

		failureOf { loader.get("http://revocation.omnisign.invalid/ca.crl") } shouldNotContain SKIPPED
		failureOf { loader.get("http://revocation.omnisign.invalid/ca.crl") } shouldContain SKIPPED
	}

	test("a server that is there is asked after another one accepted no connection") {
		val loader = RevocationDataLoader(TIMEOUT_MILLIS)
		failureOf { loader.get("http://$LOOPBACK:${unusedPort()}/ca.crl") }

		loader.get("$base/ca.crl") shouldBe crl
	}

	test("a redirect is not followed again to a server that accepted no connection") {
		val port = unusedPort()
		val loader = RevocationDataLoader(TIMEOUT_MILLIS)
		failureOf { loader.get("$base/moved/$port") } shouldNotContain SKIPPED

		SilentServer(port).use { back ->
			failureOf { loader.get("$base/moved/$port") } shouldContain SKIPPED
			back.accepted shouldBe 0
		}
		redirects shouldContainExactly listOf("$port", "$port")
	}

	test("a proxy that accepted no connection is not asked again for any server, and others are reached without it") {
		val proxyPort = unusedPort()
		val loader = RevocationDataLoader(TIMEOUT_MILLIS).behindProxy(proxyPort, bypassed = listOf(LOOPBACK))
		failureOf { loader.get("http://first.omnisign.invalid/ca.crl") } shouldNotContain SKIPPED

		SilentServer(proxyPort).use { back ->
			failureOf { loader.get("http://second.omnisign.invalid/ca.crl") } shouldContain
				"The proxy http://$LOOPBACK:$proxyPort is skipped, as it $SKIPPED"
			back.accepted shouldBe 0
		}
		loader.get("$base/ca.crl") shouldBe crl
	}

	test("a server the proxy got no answer from in time is asked for again") {
		val gone = "http://revocation.omnisign.invalid/gone/ca.crl"
		val loader = RevocationDataLoader(TIMEOUT_MILLIS).behindProxy(server.address.port)

		repeat(2) { failureOf { loader.get(gone) } shouldNotContain SKIPPED }

		askedAsProxy shouldContainExactly listOf(gone, gone)
	}

	test("an LDAP server that accepted no connection is not asked for another entry either") {
		val ldap = "ldap://$LOOPBACK:${unusedPort()}"
		val loader = RevocationDataLoader(TIMEOUT_MILLIS)

		failureOf { loader.get("$ldap/cn=Test CA?certificateRevocationList;binary") } shouldNotContain SKIPPED
		failureOf { loader.get("$ldap/cn=Another CA?certificateRevocationList;binary") } shouldContain SKIPPED
	}

	test("an FTP server that never answers is given up on") {
		SilentServer().use { silent ->
			failureOf { RevocationDataLoader(TIMEOUT_MILLIS).get("${silent.url.replace("http:", "ftp:")}/ca.crl") }
			eventually(ACCEPT_GRACE) { silent.accepted shouldBe 1 }
		}
	}

	test("an FTP server that leaves the connection unanswered is given up on") {
		withFullServer { port ->
			failureOf { RevocationDataLoader(TIMEOUT_MILLIS).get("ftp://$LOOPBACK:$port/ca.crl") }
		}
	}

	test("a file URL is read, and the file closed again") {
		val file = tempdir().resolve("ca.crl").apply { writeBytes(crl) }

		RevocationDataLoader(TIMEOUT_MILLIS).get(file.toURI().toString()) shouldBe crl
		file.delete() shouldBe true
	}

	STRETCHED.forEach { (part, answer) ->
		test("a server that stretches $part is given up on when the time of the operation is over") {
			val before = downloadThreads()
			RawHttpServer(answer).use { stretching ->
				val budget = RevocationDownloadBudget(RevocationDownloadLimits(1.seconds, 1_000, 1_000_000))
				val loader = RevocationDataLoader(LONG_TIMEOUT_MILLIS, budget = budget)

				measureTime {
					failureOf { loader.get("${stretching.url}/ca.crl") } shouldContain "the requests took 1s"
				} shouldBeLessThan SOON

				budget.warnings() shouldContainExactly limited
				eventually(ACCEPT_GRACE) {
					stretching.openConnections shouldBe 0
					(downloadThreads() - before).shouldBeEmpty()
				}
			}
		}
	}

	test("the body of a refusal counts for the size, and the connection is closed where it breaks it") {
		val refusal: OutputStream.() -> Unit = {
			send("HTTP/1.1 404 Not Found\r\nContent-Length: 1000000\r\n\r\n")
			write(ByteArray(200_000))
			flush()
		}
		RawHttpServer(refusal).use { talkative ->
			val budget = RevocationDownloadBudget(RevocationDownloadLimits(10.minutes, 1_000, maxBytes = 100_000))
			val loader = RevocationDataLoader(LONG_TIMEOUT_MILLIS, budget = budget)

			measureTime {
				failureOf { loader.get("${talkative.url}/ca.crl") } shouldContain "the answers hold 100000 bytes"
			} shouldBeLessThan SOON

			budget.warnings() shouldContainExactly limited
			eventually(ACCEPT_GRACE) { talkative.openConnections shouldBe 0 }
		}
	}

	test("a redirect with a body is followed on the connection it came on") {
		connections.clear()

		RevocationDataLoader(LONG_TIMEOUT_MILLIS).get("$base/moved-here") shouldBe crl

		connections.size shouldBe 2
		connections.distinct().size shouldBe 1
	}

	test("a refusal whose body breaks off is still that refusal") {
		RawHttpServer { send("HTTP/1.1 404 Not Found\r\nContent-Length: 1000\r\n\r\nNo such list") }.use { server ->
			val budget = RevocationDownloadBudget()

			failureOf { RevocationDataLoader(TIMEOUT_MILLIS, budget = budget).get("${server.url}/ca.crl") } shouldContain
				"HTTP status code : 404"
			budget.warnings().shouldBeEmpty()
		}
	}

	test("a request that is given up on while it is being prepared is never sent") {
		val before = downloadThreads()
		val stuck = object : ProxyConfig() {
			/** No proxy, but only once the thread is interrupted, whose flag it leaves set. */
			override fun getHttpProperties(): ProxyProperties? {
				val end = TimeSource.Monotonic.markNow() + SOON
				while (!Thread.currentThread().isInterrupted && end.hasNotPassedNow()) Thread.onSpinWait()
				return null
			}
		}
		SilentServer().use { silent ->
			val budget = RevocationDownloadBudget(RevocationDownloadLimits(1.seconds, 1_000, 1_000_000))
			val loader = RevocationDataLoader(TIMEOUT_MILLIS, budget = budget).apply { proxyConfig = stuck }

			failureOf { loader.get("${silent.url}/ca.crl") } shouldContain "Refused to wait any longer"

			eventually(ACCEPT_GRACE) { (downloadThreads() - before).shouldBeEmpty() }
			silent.accepted shouldBe 0
		}
	}

	test("a file that breaks the size is not read to its end") {
		val file = tempdir().resolve("large.crl").apply { writeBytes(ByteArray(200_000)) }
		val budget = RevocationDownloadBudget(RevocationDownloadLimits(10.minutes, 1_000, maxBytes = 100_000))

		failureOf { RevocationDataLoader(TIMEOUT_MILLIS, budget = budget).get(file.toURI().toString()) } shouldContain
			"the answers hold 100000 bytes"
		budget.warnings() shouldContainExactly limited
	}

	test("a login at a proxy is made on one connection, also when the question for it has a body") {
		mapOf(
			"NTLM" to "CORP\\alice",
			"Basic realm=\"proxy\"" to "alice",
		).forEach { (offer, username) ->
			withClue(offer) {
				FakeAuthProxy(
					listOf(offer),
					ntlmPassword = PASSWORD,
					basicCredentials = "$username:$PASSWORD",
					body = crl,
					challengeBody = ByteArray(20_000) { ' '.code.toByte() },
				).use { proxy ->
					val loader = RevocationDataLoader(LONG_TIMEOUT_MILLIS)
						.behindProxy(proxy.port, username = username, password = PASSWORD)

					loader.get("http://$LOOPBACK:${unusedPort()}/ca.crl") shouldBe crl

					proxy.connectionCount shouldBe 1
				}
			}
		}
	}

	test("a login the proxy breaks off half way fails the request, and the next one logs in again") {
		FakeAuthProxy(listOf("NTLM"), ntlmPassword = PASSWORD, body = crl, breaksOffLogin = true).use { proxy ->
			val loader = RevocationDataLoader(LONG_TIMEOUT_MILLIS)
				.behindProxy(proxy.port, username = "CORP\\alice", password = PASSWORD)
			val url = "http://$LOOPBACK:${unusedPort()}/ca.crl"

			failureOf { loader.get(url) } shouldContain "Premature end"

			loader.get(url) shouldBe crl
			proxy.ntlmLogins.size shouldBe 1
		}
	}

	test("every verifier sends its OCSP requests with the content type of one") {
		val leaf = DataLoaderTimeoutTest.certificateWithRevocationAt(base)
		val issuer = DataLoaderTimeoutTest.selfSignedCertificate()

		verifiers(issuer).forEach { (name, verifier) ->
			ocspContentTypes.clear()
			withClue(name) {
				failureOf { verifier.ocspSource.getRevocationToken(leaf, issuer) }
				ocspContentTypes shouldContainExactly listOf("application/ocsp-request")
			}
		}
	}

	test("no verifier asks a server again that accepted no connection") {
		val leaf = DataLoaderTimeoutTest.certificateWithRevocationAt("http://$LOOPBACK:${unusedPort()}")
		val issuer = DataLoaderTimeoutTest.selfSignedCertificate()

		verifiers(issuer).forEach { (name, verifier) ->
			mapOf("OCSP" to verifier.ocspSource, "CRL" to verifier.crlSource).forEach { (kind, source) ->
				withClue("$name, $kind") {
					failureOf { source.getRevocationToken(leaf, issuer) } shouldNotContain SKIPPED
					failureOf { source.getRevocationToken(leaf, issuer) } shouldContain SKIPPED
				}
			}
		}
	}
}) {
	companion object {
		/** The address every server of the spec listens on. */
		private const val LOOPBACK = "127.0.0.1"

		/** The size of an answer that DSS's own response handler would give up on. */
		private const val LARGE_BYTES = 21_000_000

		/** What the message of a request says that was not sent. */
		private const val SKIPPED = "accepted no connection earlier"

		/** The timeout of the loaders under test, in milliseconds, unless a test sets its own. */
		private const val TIMEOUT_MILLIS = 500

		/** How long a request may take before the test calls it unbounded. */
		private val WAIT_LIMIT = 20.seconds

		/** A timeout longer than [SOON], so that it does not end a request that the budget should end. */
		private const val LONG_TIMEOUT_MILLIS = 12_000

		/** More than a request takes that is given up on, and less than any server under test holds one up. */
		private val SOON = 8.seconds

		/**
		 * How long a server's accepting thread may take to count a connection, and the thread and the connection
		 * of a request that was given up on to end.
		 */
		private val ACCEPT_GRACE = 5.seconds

		/** The password the proxies with a login take. */
		private const val PASSWORD = "proxy-secret"

		/** What the user is told when a limit left something out. */
		private val limited = listOf(LocalizableText.of(MessageKey.WARNING_REVOCATION_DOWNLOADS_LIMITED))

		/** The threads that are sending a request now. */
		private fun downloadThreads(): Set<Thread> =
			Thread.getAllStackTraces().keys.filter { it.name == "revocation-download" }.toSet()

		/**
		 * Answers a server can stretch for longer than an operation may take, without ever leaving the client
		 * waiting for its timeout, by what it stretches. Each goes on for much longer than [SOON].
		 */
		private val STRETCHED: Map<String, OutputStream.() -> Unit> = mapOf(
			"the headers of its answer" to {
				send("HTTP/1.1 200 OK\r\nX-Slow: ")
				drip()
			},
			"its answer" to {
				send("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n")
				drip()
			},
			"the time before its answer" to { drip("HTTP/1.1 103 Early Hints\r\n\r\n") },
			"the body of a refusal" to {
				send("HTTP/1.1 404 Not Found\r\nContent-Length: 100000\r\n\r\n")
				drip()
			},
			"the body of a redirect" to {
				send("HTTP/1.1 302 Found\r\nLocation: /moved.crl\r\nContent-Length: 100000\r\n\r\n")
				drip()
			},
			"the body of an answer that asks for another try" to {
				send("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: 100000\r\n\r\n")
				drip()
			},
			"the pause before another try" to {
				send("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 5\r\nContent-Length: 0\r\n\r\n")
			},
		)

		/** The requests a verifier's sources send, each to the port it is given, by a name for the test titles. */
		private val REQUESTS: Map<String, RevocationDataLoader.(Int) -> Any?> = mapOf(
			"a CRL download over HTTP" to { port -> get("http://$LOOPBACK:$port/ca.crl") },
			"an OCSP request" to { port -> post("http://$LOOPBACK:$port/ocsp", byteArrayOf(1)) },
			"a CRL download over LDAP" to { port -> get("ldap://$LOOPBACK:$port/cn=Test CA?certificateRevocationList;binary") },
		)

		/**
		 * Have this loader send its requests through the proxy at [port], except those to [bypassed], and log in
		 * there as [username] unless that is `null`.
		 */
		private fun RevocationDataLoader.behindProxy(
			port: Int,
			bypassed: List<String> = emptyList(),
			username: String? = null,
			password: String? = null,
		) = apply {
			val properties = ProxyProperties().apply {
				host = LOOPBACK
				this.port = port
				excludedHosts = bypassed
				user = username
				setPassword(password?.toCharArray())
			}
			DssServiceFactory.applyProxy(this, ProxyConfig().apply { httpProperties = properties })
		}

		/** A port nothing listens on. */
		private fun unusedPort(): Int = ServerSocket(0).use { it.localPort }

		/**
		 * Run [block] with the port of a server whose queue of new connections is full. Linux and macOS
		 * leave a further connection unanswered, as when the server is gone. Windows refuses it, so there
		 * the tests that use this server cover no more than those with an [unusedPort].
		 */
		private fun withFullServer(block: (Int) -> Unit) {
			ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { full ->
				val queued = List(4) { Socket() }
				try {
					queued.forEach { runCatching { it.connect(full.localSocketAddress, 200) } }
					block(full.localPort)
				} finally {
					queued.forEach { it.close() }
				}
			}
		}

		/**
		 * The message of the [DSSExternalResourceException] that [request] fails with. The request runs on
		 * a thread of its own, for [WAIT_LIMIT] at most: one that waits without a limit would otherwise
		 * hang the whole run, as neither interrupting it nor Kotest's timeout ends a read from a socket.
		 */
		private fun failureOf(request: () -> Unit): String =
			CompletableFuture.supplyAsync { runCatching(request) }
				.get(WAIT_LIMIT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
				.exceptionOrNull()
				.shouldBeInstanceOf<DSSExternalResourceException>()
				.message
				.orEmpty()
	}
}
