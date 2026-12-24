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
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.string.shouldContain as shouldContainText
import io.kotest.matchers.string.shouldNotContain as shouldNotContainText
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.apache.hc.client5.http.ssl.TrustAllStrategy

/**
 * Verifies that a timestamp request and the download of a trusted list end where their `https` server
 * redirects them over `http`, while issuers and revocation data go on, that a timestamp server's password
 * goes only to the server at the scheme, the host and the port the configuration names, and that an error
 * about a redirect does not show the key in its address.
 *
 * Every request goes through a [FakeTunnelProxy] on the loopback interface, which stands for every server
 * too, in a tunnel for an `https` one. The loaders are the ones [DssServiceFactory] and
 * [TrustedSourceRegistry] build, made to trust the certificate at the end of that tunnel.
 */
class InsecureRedirectTest : FunSpec({

	beforeSpec {
		mockkObject(DssServiceFactory.Companion)
		every { DssServiceFactory.applyProxy(any(), any()) } answers {
			firstArg<CommonsDataLoader>().setTrustStrategy(TrustAllStrategy.INSTANCE)
			callOriginal()
		}
	}

	afterSpec { unmockkObject(DssServiceFactory.Companion) }

	val asksForLogin = Answer("401 Unauthorized", listOf("WWW-Authenticate: Basic realm=\"tsa\""))
	val login = FakeChallengingServer.basic("tsa-user:$PASSWORD")

	/** An answer that redirects a request to [location], which keeps its method and its body. */
	fun redirect(location: String) = Answer("307 Moved", listOf("Location: $location"))

	/** The configuration that sends every request through [proxy] and trusts the list at [listUrl], if any. */
	fun configFor(proxy: FakeTunnelProxy, listUrl: String? = null) = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(timeout = TIMEOUT_MS),
		crl = CrlConfig(timeout = TIMEOUT_MS),
		validation = ValidationConfig(
			checkRevocation = true,
			useEuLotl = false,
			customTrustedLists = listOfNotNull(listUrl?.let { CustomTrustedListConfig("insecure-redirect", it, null) }),
		),
		proxy = HttpProxyConfig(proxy.host, proxy.port),
	)

	/** A factory that caches the trusted lists in a directory of its own. */
	fun newFactory(): DssServiceFactory {
		val cacheDir = tempdir()
		return DssServiceFactory(
			mockk(relaxed = true),
			TrustedSourceRegistry(cacheDirectory = { cacheDir }, fetchTimeoutMillis = TIMEOUT_MS),
			AiaFetchPolicy(allowPrivateAddresses = true),
		)
	}

	/** Request a timestamp through [proxy] from the server at [url], with a login, and return the failure. */
	fun timestampFailure(proxy: FakeTunnelProxy, url: String): DSSException {
		val server = TimestampServerConfig(
			url = url, username = "tsa-user", runtimePassword = Sensitive(PASSWORD), timeout = TIMEOUT_MS,
		)
		val factory = newFactory().apply { configureProxy(configFor(proxy).proxy) }
		return shouldThrow<DSSException> {
			factory.buildTspSource(server).getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
		}
	}

	test("a timestamp request ends where its https server redirects it over http, and says why") {
		FakeTunnelProxy(listOf(null), redirect("http://tsa.test:443/tsr"), asksForLogin).use { proxy ->
			timestampFailure(proxy, "https://tsa.test/tsr").message shouldContainText
					"The server tsa.test redirected the https request to http://tsa.test:443, " +
					"where it would travel unencrypted"

			proxy.requests.map { it.line } shouldContainExactly
					listOf("CONNECT tsa.test:443 HTTP/1.1", "POST /tsr HTTP/1.1")
		}
	}

	test("the error about a redirect that leads nowhere shows no key that its address repeats") {
		val key = "k3y-of-the-account"
		listOf("https://tsa.test/tsr?key=$key", "http://tsa.test/tsr?key=$key").forEach { url ->
			mapOf(
				"https://tsa.test/moved?key=$key" to "in a circle",
				"https://tsa.test/not valid?key=$key" to "to an address that is not valid",
				"https:///moved?key=$key" to "to an address that is not valid",
			).forEach { (location, reason) ->
				withClue("$url to $location") {
					FakeTunnelProxy(listOf(null), redirect(location), http = redirect(location)).use { proxy ->
						val failure = timestampFailure(proxy, url)

						val details = TspErrorDetector().details(failure, url)
						details shouldContainText "The server tsa.test redirected the request $reason"
						details shouldNotContainText key
						failure.stackTraceToString() shouldNotContainText key
					}
				}
			}
		}
	}

	test("a trusted list is not downloaded from where its https server redirects the request over http") {
		FakeTunnelProxy(listOf(null), redirect("http://tl.test/moved.xml")).use { proxy ->
			runCatching {
				newFactory().buildValidationCertificateVerifier(configFor(proxy, "https://tl.test/tl.xml"))
			}

			val lines = proxy.requests.map { it.line }
			lines shouldContain "GET /tl.xml HTTP/1.1"
			lines shouldNotContain "GET http://tl.test/moved.xml HTTP/1.1"
		}
	}

	test("revocation data and issuers are still downloaded from where an https server redirects them over http") {
		val leaf = DataLoaderTimeoutTest.certificateWithRevocationAt("https://ca.test")
		val issuer = DataLoaderTimeoutTest.selfSignedCertificate()
		val anchors = listOf(DataLoaderTimeoutTest.trustAnchor(issuer))
		FakeTunnelProxy(listOf(null), redirect("http://ca.test/moved")).use { proxy ->
			val verifier = newFactory().buildValidationCertificateVerifier(configFor(proxy), anchors).verifier
			mapOf(
				"OCSP" to { verifier.ocspSource.getRevocationToken(leaf, issuer) },
				"CRL" to { verifier.crlSource.getRevocationToken(leaf, issuer) },
				"issuer" to { verifier.aiaSource.getCertificatesByAIA(leaf) },
			).forEach { (name, download) ->
				withClue(name) {
					val before = proxy.requests.size

					runCatching { download() }

					val method = if (name == "OCSP") "POST" else "GET"
					proxy.requests.drop(before).map { it.line } shouldContain "$method http://ca.test/moved HTTP/1.1"
				}
			}
		}
	}

	test("a redirect from http to https is followed") {
		FakeTunnelProxy(listOf(null), http = redirect("https://tsa.test/tsr")).use { proxy ->
			timestampFailure(proxy, "http://tsa.test/tsr")

			proxy.requests.map { it.line } shouldContainExactly
					listOf("POST http://tsa.test/tsr HTTP/1.1", "CONNECT tsa.test:443 HTTP/1.1", "POST /tsr HTTP/1.1")
		}
	}

	test("a timestamp server gets its password, however the scheme of its URL is written") {
		listOf("https://tsa.test/tsr", "HTTPS://tsa.test/tsr", "https://tsa.test:443/tsr").forEach { url ->
			withClue(url) {
				FakeTunnelProxy(listOf(null), asksForLogin).use { proxy ->
					timestampFailure(proxy, url)

					proxy.requests.filter { it.inTunnel }.map { it.authorization } shouldContainExactly
							listOf(null, login)
				}
			}
		}
		listOf("http://tsa.test/tsr", "HTTP://tsa.test/tsr", "http://tsa.test:80/tsr").forEach { url ->
			withClue(url) {
				FakeTunnelProxy(listOf(null), http = asksForLogin).use { proxy ->
					timestampFailure(proxy, url)

					proxy.requests.map { it.authorization } shouldContainExactly listOf(null, login)
				}
			}
		}
	}

	test("the password goes to no server of another scheme, although its host and port are the same") {
		FakeTunnelProxy(listOf(null), asksForLogin, redirect("https://tsa.test:8443/tsr")).use { proxy ->
			timestampFailure(proxy, "http://tsa.test:8443/tsr")

			proxy.requests.map { it.line to it.authorization } shouldContainExactly listOf(
				"POST http://tsa.test:8443/tsr HTTP/1.1" to null,
				"CONNECT tsa.test:8443 HTTP/1.1" to null,
				"POST /tsr HTTP/1.1" to null,
			)
		}
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxy answers at once. */
		private const val TIMEOUT_MS = 5_000

		/** The password of the timestamp server's login. */
		private const val PASSWORD = "s3cret"
	}
}
