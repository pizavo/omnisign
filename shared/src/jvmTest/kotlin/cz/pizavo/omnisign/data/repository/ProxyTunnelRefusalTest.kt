package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.FakeTunnelProxy.Answer
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.commons.HostConnection
import eu.europa.esig.dss.service.http.commons.UserCredentials
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier
import org.apache.hc.client5.http.ssl.TrustAllStrategy
import org.bouncycastle.asn1.cmp.PKIFailureInfo
import org.bouncycastle.asn1.cmp.PKIFreeText
import org.bouncycastle.asn1.cmp.PKIStatus
import org.bouncycastle.asn1.cmp.PKIStatusInfo
import org.bouncycastle.asn1.tsp.TimeStampResp
import java.net.InetAddress

/**
 * Verifies that no loader takes a proxy's answer to a `CONNECT` for the answer of the `https` server the
 * tunnel should have led to: it follows no redirect in it, sends no login to where it points, repeats no
 * request because of its status, and reads nothing in its body, but fails with an error that names the
 * proxy and the status. What comes out of the tunnel is still the server's answer.
 *
 * The proxy is a [FakeTunnelProxy] on the loopback interface, which stands for every server too. The
 * names end in `.test`, which no DNS server knows, so nothing leaves the machine.
 */
class ProxyTunnelRefusalTest : FunSpec({

	/** DSS's settings for [proxy], with the login [username] and [PASSWORD] when there is a username. */
	fun settings(proxy: FakeTunnelProxy, username: String? = null): ProxyConfig {
		val properties = ProxyProperties().apply {
			host = proxy.host
			port = proxy.port
			if (username != null) {
				user = username
				setPassword(PASSWORD.toCharArray())
			}
		}
		return ProxyConfig().apply {
			httpProperties = properties
			httpsProperties = properties
		}
	}

	/** This loader, sent through [proxy], with the login [username] if any, and trusting the end of its tunnel. */
	fun <T : CommonsDataLoader> T.through(proxy: FakeTunnelProxy, username: String? = null): T = apply {
		DssServiceFactory.applyTimeout(this, TIMEOUT_MS)
		setTrustStrategy(TrustAllStrategy.INSTANCE)
		setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
		proxyConfig = settings(proxy, username)
	}

	/** A resolver that gives `ca.test` a public address and the proxy its own, and asks no DNS server. */
	fun resolver() = mockk<DnsResolver> {
		every { resolve(any()) } answers {
			arrayOf(InetAddress.getByName(if (firstArg<String>() == "ca.test") "8.8.8.8" else "127.0.0.1"))
		}
	}

	/** Each kind of loader OmniSign has, sent through [proxy], by a name for the clues. */
	fun loaders(proxy: FakeTunnelProxy): Map<String, DataLoader> = mapOf(
		"timestamps and trusted lists" to ProxyAuthDataLoader().through(proxy),
		"revocation data" to RevocationDataLoader(TIMEOUT_MS).through(proxy),
		"issuers" to AiaDataLoader(TIMEOUT_MS, allowPrivateAddresses = true, proxy = settings(proxy)),
		"issuers at public addresses" to AiaDataLoader(
			TIMEOUT_MS,
			allowPrivateAddresses = false,
			resolver = resolver(),
			proxy = settings(proxy),
		),
	)

	val config = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(timeout = TIMEOUT_MS),
		crl = CrlConfig(timeout = TIMEOUT_MS),
		validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
	)

	/** A factory whose loaders go through [proxy] and whose trusted lists are cached in a directory of its own. */
	fun factoryThrough(proxy: FakeTunnelProxy): DssServiceFactory {
		val cacheDir = tempdir()
		return DssServiceFactory(
			mockk(relaxed = true),
			TrustedSourceRegistry(cacheDirectory = { cacheDir }, fetchTimeoutMillis = TIMEOUT_MS),
			AiaFetchPolicy(allowPrivateAddresses = true),
		).apply { configureProxy(HttpProxyConfig(proxy.host, proxy.port)) }
	}

	/** Request a timestamp from `https://tsa.test/tsr` through [proxy], with a login, and return the failure. */
	fun timestampFailureThrough(proxy: FakeTunnelProxy): DSSExternalResourceException {
		val server = TimestampServerConfig(
			url = "https://tsa.test/tsr",
			username = "tsa-user",
			runtimePassword = Sensitive(PASSWORD),
			timeout = TIMEOUT_MS,
		)
		return shouldThrow<DSSExternalResourceException> {
			factoryThrough(proxy).buildTspSource(server).getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
		}
	}

	/** What the error of a request for [server] says when [proxy] answered its `CONNECT` with [status]. */
	fun refusal(proxy: FakeTunnelProxy, server: String, status: Int) =
		"The proxy ${proxy.host}:${proxy.port} did not open a connection to $server, " +
				"but answered with the HTTP status $status"

	test("no loader takes the answer to a CONNECT for the server's, whatever its status, headers and body") {
		STATUSES.forEach { status ->
			val answer = Answer(
				"$status Hinted",
				listOf(
					"Location: http://ca.test:443/moved",
					"WWW-Authenticate: Basic realm=\"tsa\"",
					"Proxy-Authenticate: Basic realm=\"proxy\"",
					"Retry-After: 0",
				),
				"Bodily text".encodeToByteArray(),
			)
			FakeTunnelProxy(listOf(answer)).use { proxy ->
				loaders(proxy).forEach { (name, loader) ->
					withClue("$status for $name") {
						val before = proxy.requests.size

						val message = shouldThrow<DSSExternalResourceException> { loader.get("https://ca.test/file") }
							.message

						message shouldContain refusal(proxy, "ca.test:443", status)
						message shouldNotContain "Hinted"
						message shouldNotContain "Bodily"
						proxy.requests.drop(before).map { it.line } shouldContainExactly
								listOf("CONNECT ca.test:443 HTTP/1.1")
					}
				}
			}
		}
	}

	test("a timestamp request and its password do not go to the http address a proxy redirects them to") {
		val asksForLogin = Answer("401 Unauthorized", listOf("WWW-Authenticate: Basic realm=\"tsa\""))
		mapOf(
			302 to listOf("Location: http://tsa.test:443/tsr"),
			307 to listOf("Location: http://tsa.test:443/tsr"),
			401 to asksForLogin.headers,
		).forEach { (status, headers) ->
			withClue(status) {
				FakeTunnelProxy(listOf(Answer("$status Answer", headers)), http = asksForLogin).use { proxy ->
					timestampFailureThrough(proxy).message shouldContain refusal(proxy, "tsa.test:443", status)

					proxy.requests.map { it.line } shouldContainExactly listOf("CONNECT tsa.test:443 HTTP/1.1")
					proxy.requests.single().authorization.shouldBeNull()
				}
			}
		}
	}

	test("a timestamp reply in a proxy's own answer is not the timestamp server's") {
		val status = PKIStatusInfo(PKIStatus.rejection, PKIFreeText("Refused"), PKIFailureInfo(PKIFailureInfo.badAlg))
		val reply = TimeStampResp(status, null).encoded
		listOf(400, 407, 500).forEach { code ->
			withClue(code) {
				val answer = Answer("$code Answer", listOf("Content-Type: application/timestamp-reply"), reply)
				FakeTunnelProxy(listOf(answer)).use { proxy ->
					val failure = timestampFailureThrough(proxy)

					failure.message shouldContain refusal(proxy, "tsa.test:443", code)
					TspErrorDetector().parsePkiFailureReason(failure).shouldBeNull()
				}
			}
		}
	}

	test("a trusted list is not downloaded from where a proxy redirects the request for it") {
		listOf(302, 307).forEach { status ->
			withClue(status) {
				val answer = Answer("$status Answer", listOf("Location: http://evil.test/tl.xml"))
				FakeTunnelProxy(listOf(answer)).use { proxy ->
					val list = CustomTrustedListConfig("tunnel-refusal-$status", "https://tl.test/tl.xml", null)
					val withList = config.copy(
						validation = config.validation.copy(customTrustedLists = listOf(list)),
						proxy = HttpProxyConfig(proxy.host, proxy.port),
					)

					runCatching { factoryThrough(proxy).buildValidationCertificateVerifier(withList) }

					proxy.requests.map { it.line }.toSet() shouldBe setOf("CONNECT tl.test:443 HTTP/1.1")
				}
			}
		}
	}

	test("a verifier's requests for revocation data and an issuer end at the proxy's answer") {
		val leaf = DataLoaderTimeoutTest.certificateWithRevocationAt("https://ca.test")
		val issuer = DataLoaderTimeoutTest.selfSignedCertificate()
		val anchors = listOf(DataLoaderTimeoutTest.trustAnchor(issuer))
		FakeTunnelProxy(listOf(Answer("307 Answer", listOf("Location: http://evil.test/ca")))).use { proxy ->
			val throughProxy = config.copy(proxy = HttpProxyConfig(proxy.host, proxy.port))
			val verifier = factoryThrough(proxy).buildValidationCertificateVerifier(throughProxy, anchors).verifier

			runCatching { verifier.ocspSource.getRevocationToken(leaf, issuer) }
			runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }
			runCatching { verifier.aiaSource.getCertificatesByAIA(leaf) }

			proxy.requests.map { it.line } shouldContainExactly List(3) { "CONNECT ca.test:443 HTTP/1.1" }
		}
	}

	test("what comes out of the tunnel is the server's answer, as before") {
		FakeTunnelProxy(listOf(null), server = Answer("200 OK", body = BODY)).use { proxy ->
			ProxyAuthDataLoader().through(proxy).get("https://tsa.test/tsr") shouldBe BODY
			RevocationDataLoader(TIMEOUT_MS).through(proxy).post("https://tsa.test/tsr", BODY) shouldBe BODY
			proxy.requests.count { it.inTunnel } shouldBe 2
		}
		FakeTunnelProxy(listOf(null), server = Answer("404 Not Found")).use { proxy ->
			val message = shouldThrow<DSSExternalResourceException> {
				ProxyAuthDataLoader().through(proxy).get("https://tsa.test/tsr")
			}.message

			message shouldContain "404"
			message shouldNotContain "The proxy"
		}
	}

	test("the answer to the CONNECT of a second tunnel is not the server's either") {
		val redirect = Answer("307 Answer", listOf("Location: http://tsa.test:443/tsr"))
		val asksForLogin = Answer("401 Unauthorized", listOf("WWW-Authenticate: Basic realm=\"tsa\""))
		FakeTunnelProxy(listOf(null, redirect), server = asksForLogin, http = asksForLogin).use { proxy ->
			val loader = ProxyAuthDataLoader().through(proxy).apply {
				addAuthentication(HostConnection("tsa.test", 443), UserCredentials("tsa", PASSWORD.toCharArray()))
			}

			shouldThrow<DSSExternalResourceException> { loader.post("https://tsa.test/tsr", BODY) }
				.message shouldContain refusal(proxy, "tsa.test:443", 307)

			proxy.requests.map { it.line } shouldContainExactly
					listOf("CONNECT tsa.test:443 HTTP/1.1", "POST /tsr HTTP/1.1", "CONNECT tsa.test:443 HTTP/1.1")
			proxy.requests.mapNotNull { it.authorization }.shouldBeEmpty()
		}
	}

	test("a login the proxy took goes out once when it then opens no tunnel") {
		listOf(403, 502, 503).forEach { status ->
			withClue(status) {
				val answer = Answer("$status Answer", listOf("Retry-After: 0"))
				FakeTunnelProxy(listOf(answer), credentials = "alice:$PASSWORD").use { proxy ->
					val loader = ProxyAuthDataLoader().through(proxy, username = "alice")

					shouldThrow<DSSExternalResourceException> { loader.get("https://tsa.test/tsr") }
						.message shouldContain refusal(proxy, "tsa.test:443", status)

					proxy.requests.map { it.proxyAuthorization } shouldContainExactly
							listOf(null, FakeChallengingServer.basic("alice:$PASSWORD"))
				}
			}
		}
	}

	test("over http, where a proxy answers in the server's place, its answer still counts") {
		FakeTunnelProxy(listOf(null), http = Answer("200 OK", body = BODY)).use { proxy ->
			loaders(proxy).forEach { (name, loader) ->
				withClue(name) { loader.get("http://ca.test/file") shouldBe BODY }
			}
		}
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxy answers at once. */
		private const val TIMEOUT_MS = 5_000

		/** The password of every login. */
		private const val PASSWORD = "s3cret"

		/** What a server answers a request it accepts with. */
		private val BODY = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01)

		/** The statuses a proxy answers a `CONNECT` with when it opens no tunnel. */
		private val STATUSES = listOf(204, 302, 307, 400, 401, 403, 407, 429, 500, 502, 503, 504)
	}
}
