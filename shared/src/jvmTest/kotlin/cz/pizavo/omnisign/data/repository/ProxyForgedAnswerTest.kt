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
import io.mockk.unmockkObject

/**
 * Verifies that nothing a proxy sends in clear text behind the `200` that opens a tunnel is ever read as
 * the answer of the `https` server at its end, by any loader ([ProxiedRequests]), although the TLS
 * handshake with that server would succeed: the request fails with an error that names the proxy and
 * holds nothing of what it sent.
 *
 * The proxy is a [FakeTunnelProxy] on the loopback interface, which stands for every server too.
 */
class ProxyForgedAnswerTest : FunSpec({

	beforeSpec { ProxiedRequests.trustEveryCertificate() }

	afterSpec { unmockkObject(DssServiceFactory.Companion) }

	/**
	 * Expect each of [requests] to fail because [proxy] answered in the server's place, and to say nothing
	 * of what it sent.
	 */
	fun shouldBeRefused(proxy: FakeTunnelProxy, requests: ProxiedRequests) {
		val reason = "The proxy ${proxy.host}:${proxy.port} answered in the place of ${ProxiedRequests.SERVER}"

		requests.outcomes().filterValues { reason !in it || "FORGED" in it || "evil" in it }.shouldBeEmpty()
	}

	/** An HTTP answer in clear text with [status], [headers] and the body `FORGED`. */
	fun forged(status: String, vararg headers: String): ByteArray =
		(listOf("HTTP/1.1 $status", *headers, "Content-Length: 6").joinToString("\r\n") + "\r\n\r\nFORGED")
			.encodeToByteArray()

	test("what a proxy sends right behind its 200 is no server's answer, for any loader") {
		mapOf(
			"an answer" to forged("200 OK"),
			"a redirect" to forged("302 Found", "Location: https://evil.test/file"),
			"a request for a login" to forged("401 Unauthorized", "WWW-Authenticate: Basic realm=\"ca\""),
			"a single byte" to byteArrayOf('H'.code.toByte()),
		).forEach { (what, behind) ->
			withClue(what) {
				FakeTunnelProxy(listOf(null), server = Answer("200 OK", body = HONEST), behind = behind).use { proxy ->
					val requests = ProxiedRequests(proxy)

					shouldBeRefused(proxy, requests)

					proxy.requests.map { it.line } shouldContainExactly
							List(requests.size) { "CONNECT ${ProxiedRequests.SERVER} HTTP/1.1" }
				}
			}
		}
	}

	test("a proxy that sends nothing behind its 200 leads every loader to the server, also after a login") {
		listOf(false, true).forEach { asksForLogin ->
			withClue("asks for a login: $asksForLogin") {
				FakeTunnelProxy(
					listOf(null),
					server = Answer("200 OK", body = HONEST),
					renewsNonce = asksForLogin,
				).use { proxy ->
					ProxiedRequests(proxy, logsIn = asksForLogin).outcomes()
						.filterValues { it != ProxiedRequests.answered(HONEST) }.shouldBeEmpty()
				}
			}
		}
	}

	test("nor is what it sends behind the 200 to a login on a connection it has asked for one on") {
		FakeTunnelProxy(
			listOf(null),
			server = Answer("200 OK", body = HONEST),
			renewsNonce = true,
			behind = forged("200 OK"),
		).use { proxy ->
			val requests = ProxiedRequests(proxy, logsIn = true)

			shouldBeRefused(proxy, requests)

			val logins = proxy.requests.filter { it.proxyAuthorization != null }
			proxy.requests.size shouldBe 3 * requests.size
			logins.map { it.clientPort } shouldContainExactly
					logins.filterIndexed { index, _ -> index % 2 == 0 }.flatMap { listOf(it.clientPort, it.clientPort) }
		}
	}

	test("what it sends once the TLS handshake has begun is refused by the handshake") {
		FakeTunnelProxy(listOf(null), late = forged("200 OK")).use { proxy ->
			ProxiedRequests(proxy).outcomes().filterValues { "FORGED" in it || "The proxy" in it }.shouldBeEmpty()

			proxy.requests.none { it.inTunnel } shouldBe true
		}
	}

	test("a timestamp that fails this way is the proxy's failure, and counts as an unreachable server") {
		FakeTunnelProxy(listOf(null), behind = forged("200 OK")).use { proxy ->
			val failure = shouldThrow<DSSException> { ProxiedRequests(proxy).timestamp() }

			TspErrorDetector().userMessage(failure, ProxiedRequests.URL) shouldBe
					LocalizableText.of(MessageKey.TIMESTAMP_PROXY_REFUSED, ProxiedRequests.URL)
			TspErrorDetector().classify(failure, ProxiedRequests.URL) shouldBe TimestampFailureKind.UNREACHABLE
		}
	}
}) {
	companion object {
		/** What the server at the end of a tunnel answers with. */
		private val HONEST = "HONEST".encodeToByteArray()
	}
}
