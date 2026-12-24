package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.FakeTunnelProxy.Answer
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import java.net.ServerSocket

/**
 * Verifies that an error names the proxy when the proxy, not the server, kept a request from being
 * answered: one that is not running, one that opens no tunnel, one that refuses its login, and one that
 * asks for a login that is not configured. For a timestamp the message says so too, and a renewal run
 * counts it as it counts a server it cannot reach, also when the URL of the timestamp server holds a key
 * that no error may show.
 *
 * The proxy is a [FakeTunnelProxy] on the loopback interface, or a port there that nothing listens on.
 */
class ProxyFailureMessageTest : FunSpec({

	val detector = TspErrorDetector()
	val nobody = HttpProxyConfig("127.0.0.1", ServerSocket(0).use { it.localPort })

	/** A factory whose loaders go through [proxy]. */
	fun factoryThrough(proxy: HttpProxyConfig) =
		DssServiceFactory(mockk(relaxed = true), TrustedSourceRegistry(), AiaFetchPolicy(allowPrivateAddresses = true))
			.apply { configureProxy(proxy) }

	/** Why a timestamp request to [url] through [proxy] failed. */
	fun timestampFailure(proxy: HttpProxyConfig, url: String): DSSException = shouldThrow<DSSException> {
		factoryThrough(proxy).buildTspSource(TimestampServerConfig(url = url, timeout = TIMEOUT_MS))
			.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
	}

	test("a proxy that is not running is the one that could not be reached") {
		listOf("http://tsa.test/tsr", "https://tsa.test/tsr", "https://tsa.test/tsr?key=token").forEach { url ->
			withClue(url) {
				val failure = timestampFailure(nobody, url)

				failure.message shouldContain "The proxy ${nobody.host}:${nobody.port} could not be reached: "
				detector.isTimestampRequestFailure(failure, url) shouldBe true
				detector.userMessage(failure, url) shouldBe
						LocalizableText.of(MessageKey.TIMESTAMP_PROXY_UNREACHABLE, shownUrl(url))
				detector.classify(failure, url) shouldBe TimestampFailureKind.UNREACHABLE
			}
		}
	}

	test("a proxy that opens no tunnel is the one that kept the request") {
		listOf("https://tsa.test/tsr", "https://tsa.test/tsr?key=token").forEach { url ->
			listOf(403, 407, 502, 504).forEach { status ->
				withClue("$url, $status") {
					FakeTunnelProxy(listOf(Answer("$status Answer"))).use { proxy ->
						val failure = timestampFailure(HttpProxyConfig(proxy.host, proxy.port), url)

						failure.message shouldContain
								"The proxy ${proxy.host}:${proxy.port} did not open a connection"
						detector.isTimestampRequestFailure(failure, url) shouldBe true
						detector.userMessage(failure, url) shouldBe
								LocalizableText.of(MessageKey.TIMESTAMP_PROXY_REFUSED, shownUrl(url))
						detector.classify(failure, url) shouldBe TimestampFailureKind.UNREACHABLE
					}
				}
			}
		}
	}

	test("so is a proxy that refuses the login") {
		listOf("http://tsa.test/tsr", "https://tsa.test/tsr", "https://tsa.test/tsr?key=token").forEach { url ->
			withClue(url) {
				FakeTunnelProxy(listOf(null), credentials = "alice:new").use { proxy ->
					val login = HttpProxyConfig(
						proxy.host, proxy.port, username = "alice", runtimePassword = Sensitive("old"),
					)

					val failure = timestampFailure(login, url)

					failure.message shouldContain "refused the username and password of 'alice'"
					detector.userMessage(failure, url) shouldBe
							LocalizableText.of(MessageKey.TIMESTAMP_PROXY_REFUSED, shownUrl(url))
					detector.classify(failure, url) shouldBe TimestampFailureKind.UNREACHABLE
				}
			}
		}
	}

	test("so is a proxy that asks for a login when none is configured") {
		listOf("http://tsa.test/tsr", "http://tsa.test/tsr?key=token").forEach { url ->
			withClue(url) {
				FakeTunnelProxy(listOf(null), credentials = "alice:new").use { proxy ->
					val failure = timestampFailure(HttpProxyConfig(proxy.host, proxy.port), url)

					failure.message shouldContain "The proxy ${proxy.host}:${proxy.port} asks for a login"
					detector.isTimestampRequestFailure(failure, url) shouldBe true
					detector.userMessage(failure, url) shouldBe
							LocalizableText.of(MessageKey.TIMESTAMP_PROXY_REFUSED, shownUrl(url))
					detector.classify(failure, url) shouldBe TimestampFailureKind.UNREACHABLE
				}
			}
		}
	}

	test("the question for a login that comes with an issuer's download is not blamed on the proxy") {
		FakeTunnelProxy(listOf(null), credentials = "alice:new").use { proxy ->
			val settings = HttpProxyConfig(proxy.host, proxy.port)
			val config = factoryThrough(settings).configureProxy(settings)
			val question = "The proxy ${proxy.host}:${proxy.port} asks for a login"

			shouldThrow<DSSExternalResourceException> {
				RevocationDataLoader(TIMEOUT_MS).apply { DssServiceFactory.applyProxy(this, config) }
					.get("http://ca.test/ca.crl")
			}.message shouldContain question
			shouldThrow<DSSExternalResourceException> {
				AiaDataLoader(TIMEOUT_MS, allowPrivateAddresses = true, proxy = config).get("http://ca.test/ca.cer")
			}.message shouldNotContain question
		}
	}

	test("the error of a revocation request names the proxy too, which is then skipped for the operation") {
		val loader = RevocationDataLoader(TIMEOUT_MS).apply {
			DssServiceFactory.applyProxy(this, factoryThrough(nobody).configureProxy(nobody))
		}

		shouldThrow<DSSExternalResourceException> { loader.get("https://ca.test/ca.crl") }
			.message shouldContain "The proxy ${nobody.host}:${nobody.port} could not be reached: "
		shouldThrow<DSSExternalResourceException> { loader.get("http://other.test/ca.crl") }
			.message shouldContain "is skipped, as it accepted no connection earlier in this operation"
	}

	test("one server a proxy opens no tunnel to does not have the proxy skipped for the others") {
		FakeTunnelProxy(listOf(Answer("502 Answer")), http = Answer("200 OK", body = byteArrayOf(1))).use { proxy ->
			val loader = RevocationDataLoader(TIMEOUT_MS).apply {
				val settings = HttpProxyConfig(proxy.host, proxy.port)
				DssServiceFactory.applyProxy(this, factoryThrough(settings).configureProxy(settings))
			}

			shouldThrow<DSSExternalResourceException> { loader.get("https://ca.test/ca.crl") }
			loader.get("http://other.test/ca.crl") shouldBe byteArrayOf(1)
		}
	}

	test("an issuer download names the proxy that is not running") {
		val settings = factoryThrough(nobody).configureProxy(nobody)
		val loader = AiaDataLoader(TIMEOUT_MS, allowPrivateAddresses = true, proxy = settings)

		shouldThrow<DSSExternalResourceException> { loader.get("http://ca.test/ca.cer") }
			.message shouldContain "The proxy ${nobody.host}:${nobody.port} could not be reached: "
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxy answers at once. */
		private const val TIMEOUT_MS = 5_000
	}
}
