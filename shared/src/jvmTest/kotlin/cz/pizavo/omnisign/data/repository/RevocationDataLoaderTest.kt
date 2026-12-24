package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [RevocationDataLoader] does not let a server that is gone hold up an operation: how
 * long it waits for a connection, that it asks a server that accepted none only once, that it goes on
 * asking every other server, that behind a proxy all this holds for the proxy, and that LDAP and FTP
 * downloads end at the timeout too. The last tests send requests through the sources of the verifiers
 * [DssServiceFactory] builds.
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
	val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
		createContext("/ca.crl") { exchange ->
			exchange.sendResponseHeaders(200, crl.size.toLong())
			exchange.responseBody.use { it.write(crl) }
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

		/** What the message of a request says that was not sent. */
		private const val SKIPPED = "accepted no connection earlier"

		/** The timeout of the loaders under test, in milliseconds, unless a test sets its own. */
		private const val TIMEOUT_MILLIS = 500

		/** How long a request may take before the test calls it unbounded. */
		private val WAIT_LIMIT = 20.seconds

		/** How long a [SilentServer]'s accepting thread may take to count a connection. */
		private val ACCEPT_GRACE = 5.seconds

		/** The requests a verifier's sources send, each to the port it is given, by a name for the test titles. */
		private val REQUESTS: Map<String, RevocationDataLoader.(Int) -> Any?> = mapOf(
			"a CRL download over HTTP" to { port -> get("http://$LOOPBACK:$port/ca.crl") },
			"an OCSP request" to { port -> post("http://$LOOPBACK:$port/ocsp", byteArrayOf(1)) },
			"a CRL download over LDAP" to { port -> get("ldap://$LOOPBACK:$port/cn=Test CA?certificateRevocationList;binary") },
		)

		/** Have this loader send its requests through the proxy at [port], except those to [bypassed]. */
		private fun RevocationDataLoader.behindProxy(port: Int, bypassed: List<String> = emptyList()) = apply {
			val properties = ProxyProperties().apply {
				host = LOOPBACK
				this.port = port
				excludedHosts = bypassed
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
