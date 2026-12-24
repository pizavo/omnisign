package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.FakeTunnelProxy.Answer
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.model.DSSException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.spyk
import io.mockk.unmockkObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies that a proxy that gives no proper answer to a `CONNECT` is named as the cause by every loader
 * ([ProxiedRequests]), and not the server, which was never asked: one that closes the connection, one that
 * answers with something that is no HTTP, and one that stays silent. HttpClient sends no such request
 * again, so the proxy's login goes out once. Once the proxy has opened the tunnel, nobody can tell which
 * side ended the connection, so the proxy is no longer named.
 *
 * The proxy is a [FakeTunnelProxy] on the loopback interface.
 */
class ProxyNoAnswerTest : FunSpec({

	beforeSpec { ProxiedRequests.trustEveryCertificate() }

	afterSpec { unmockkObject(DssServiceFactory.Companion) }

	/** What the error says when [proxy] gave something other than an answer. */
	fun noValidAnswer(proxy: FakeTunnelProxy) = "The proxy ${proxy.host}:${proxy.port} gave no valid answer " +
			"when it was asked for a connection to ${ProxiedRequests.SERVER}"

	/** What the error says when [proxy] stayed silent. */
	fun noAnswerInTime(proxy: FakeTunnelProxy) = "The proxy ${proxy.host}:${proxy.port} did not answer in time " +
			"when it was asked for a connection to ${ProxiedRequests.SERVER}"

	test("a proxy that breaks off instead of answering is the cause, and is asked once by each request") {
		breaks.forEach { (what, bytes) ->
			withClue(what) {
				FakeTunnelProxy(listOf(null), breaksWith = bytes).use { proxy ->
					val requests = ProxiedRequests(proxy)

					requests.outcomes().filterValues { noValidAnswer(proxy) !in it || "FORGED" in it }.shouldBeEmpty()

					proxy.requests.map { it.line } shouldContainExactly
							List(requests.size) { "CONNECT ${ProxiedRequests.SERVER} HTTP/1.1" }
				}
			}
		}
	}

	test("a proxy that stays silent is the cause, and is asked once by each request") {
		FakeTunnelProxy(listOf(null), isSilent = true).use { proxy ->
			val requests = ProxiedRequests(proxy, timeoutMillis = 500)

			requests.outcomes().filterValues { noAnswerInTime(proxy) !in it }.shouldBeEmpty()

			proxy.requests.size shouldBe requests.size
		}
	}

	test("a login the proxy does not answer goes out once") {
		listOf(false, true).forEach { isSilent ->
			withClue("silent: $isSilent") {
				FakeTunnelProxy(
					listOf(null),
					credentials = "alice:${ProxiedRequests.PASSWORD}",
					breaksWith = ByteArray(0),
					isSilent = isSilent,
				).use { proxy ->
					val requests = ProxiedRequests(proxy, logsIn = true, timeoutMillis = 500)
					val reason = if (isSilent) noAnswerInTime(proxy) else noValidAnswer(proxy)

					requests.outcomes().filterValues { reason !in it }.shouldBeEmpty()

					proxy.requests.map { it.proxyAuthorization } shouldContainExactly
							List(requests.size) { listOf(null, LOGIN) }.flatten()
				}
			}
		}
	}

	test("a proxy that closes the connection after it asked for the login, without saying so, still gets it once") {
		FakeTunnelProxy(
			listOf(null),
			server = Answer("200 OK", body = HONEST),
			credentials = "alice:${ProxiedRequests.PASSWORD}",
			announcesClose = false,
		).use { proxy ->
			val requests = ProxiedRequests(proxy, logsIn = true)

			requests.outcomes().filterValues { it != ProxiedRequests.answered(HONEST) }.shouldBeEmpty()

			proxy.requests.filter { !it.inTunnel }.map { it.proxyAuthorization } shouldContainExactly
					List(requests.size) { listOf(null, LOGIN) }.flatten()
		}
	}

	test("a connection that ends once the tunnel is open is not put down to the proxy, whether closed or reset") {
		listOf(false, true).forEach { isReset ->
			withClue("reset: $isReset") {
				val isOpen = CountDownLatch(1)
				val hasEnded = CountDownLatch(1)
				val guard = spyk(ProxyLoginGuard()) {
					every { accepted(any()) } answers {
						isOpen.countDown()
						hasEnded.await(10, TimeUnit.SECONDS)
						Thread.sleep(100)
						callOriginal()
					}
				}
				FakeTunnelProxy(
					listOf(null),
					credentials = "alice:${ProxiedRequests.PASSWORD}",
					onTunnel = { connection ->
						isOpen.await(10, TimeUnit.SECONDS)
						if (isReset) connection.setSoLinger(true, 0)
						connection.close()
						hasEnded.countDown()
					},
				).use { proxy ->
					val failure = shouldThrow<DSSException> {
						ProxiedRequests(proxy, logsIn = true, loginGuard = guard).timestamp()
					}

					hasEnded.count shouldBe 0
					failure.message shouldNotContain "The proxy"
					TspErrorDetector().userMessage(failure, ProxiedRequests.URL) shouldBe
							LocalizableText.of(MessageKey.TIMESTAMP_SERVER_UNREACHABLE, ProxiedRequests.URL)
					TspErrorDetector().classify(failure, ProxiedRequests.URL) shouldBe TimestampFailureKind.UNREACHABLE
				}
			}
		}
	}

	test("a timestamp that fails this way is the proxy's failure, and counts as an unreachable server") {
		(breaks + ("silence" to null)).forEach { (what, bytes) ->
			withClue(what) {
				FakeTunnelProxy(listOf(null), breaksWith = bytes, isSilent = bytes == null).use { proxy ->
					val failure = shouldThrow<DSSException> { ProxiedRequests(proxy, timeoutMillis = 500).timestamp() }

					failure.message shouldContain "The proxy ${proxy.host}:${proxy.port} "
					TspErrorDetector().userMessage(failure, ProxiedRequests.URL) shouldBe
							LocalizableText.of(MessageKey.TIMESTAMP_PROXY_REFUSED, ProxiedRequests.URL)
					TspErrorDetector().classify(failure, ProxiedRequests.URL) shouldBe TimestampFailureKind.UNREACHABLE
				}
			}
		}
	}
}) {
	companion object {
		/** What the server at the end of a tunnel answers with. */
		private val HONEST = "HONEST".encodeToByteArray()

		/** The header that carries the login of [ProxiedRequests]. */
		private val LOGIN = FakeChallengingServer.basic("alice:${ProxiedRequests.PASSWORD}")

		/** What a proxy may send before it closes the connection, by a name for the clues. */
		private val breaks: Map<String, ByteArray> = mapOf(
			"nothing" to "",
			"no HTTP" to "220 FORGED mail server\r\n",
			"no HTTP for long" to "FORGED\r\n".repeat(200),
			"a status that is no number" to "HTTP/1.1 FORGED\r\n\r\n",
			"a header that is none" to "HTTP/1.1 200 OK\r\nFORGED\r\n\r\n",
			"a refusal that breaks off" to "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 100\r\n\r\nFORGED",
			"a challenge that breaks off" to "HTTP/1.1 407 Proxy Authentication Required\r\n" +
					"Proxy-Authenticate: Basic realm=\"proxy\"\r\nContent-Length: 100\r\n\r\nFORGED",
		).mapValues { (_, text) -> text.encodeToByteArray() }
	}
}
