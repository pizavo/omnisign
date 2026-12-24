package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor
import org.apache.hc.core5.http.io.HttpClientConnection
import org.apache.hc.core5.http.message.BasicClassicHttpRequest
import org.apache.hc.core5.http.message.BasicClassicHttpResponse
import org.apache.hc.core5.io.CloseMode
import org.apache.hc.core5.util.Timeout
import java.net.SocketException

/**
 * Verifies that a [ProxyTunnelRequestExecutor] lets a tunnel begin only when nothing came behind the
 * `200` that opens it, and notes until when the proxy is the one that has to answer. The connection and
 * the executor that uses it are mocks, so nothing is sent.
 */
class ProxyTunnelRequestExecutorTest : FunSpec({

	val target = HttpHost("https", "tsa.test", 443)
	lateinit var tunnel: ProxyTunnelAttempt
	lateinit var context: HttpClientContext

	beforeTest {
		tunnel = ProxyTunnelAttempt(HttpHost("http", "proxy.test", 3128), target)
		context = HttpClientContext.create().apply { setAttribute(ProxyTunnelAttempt.ATTRIBUTE, tunnel) }
	}

	/** A connection on which more [hasArrived] than the answer that was read. */
	fun connection(hasArrived: Boolean) = mockk<HttpClientConnection>(relaxed = true) {
		every { isDataAvailable(any()) } returns hasArrived
	}

	/** Send a request with [method] on [connection], which [answer] answers. */
	fun send(method: String, connection: HttpClientConnection, answer: () -> ClassicHttpResponse): ClassicHttpResponse {
		val request = BasicClassicHttpRequest(method, target, "tsa.test:443")
		val next = mockk<HttpRequestExecutor> {
			every { execute(request, connection, null, context) } answers { answer() }
		}
		return ProxyTunnelRequestExecutor(next).execute(request, connection, context)
	}

	/** Send a request with [method] on [connection], which is answered with [answer]. */
	fun send(method: String, connection: HttpClientConnection, answer: ClassicHttpResponse): ClassicHttpResponse =
		send(method, connection) { answer }

	test("a tunnel in which something waits before TLS begins is closed, with the proxy named as the cause") {
		val connection = connection(hasArrived = true)

		shouldThrow<ProxyForgedAnswerException> { send("CONNECT", connection, BasicClassicHttpResponse(200)) }
			.message shouldBe "The proxy proxy.test:3128 answered in the place of tsa.test:443, " +
				"before the encrypted connection to it began"

		verify(exactly = 1) { connection.close(CloseMode.IMMEDIATE) }
		tunnel.isPending shouldBe false
	}

	test("a tunnel in which nothing waits begins after a millisecond") {
		val connection = connection(hasArrived = false)
		val answer = BasicClassicHttpResponse(200)

		send("CONNECT", connection, answer) shouldBeSameInstanceAs answer

		verify(exactly = 1) { connection.isDataAvailable(Timeout.ONE_MILLISECOND) }
		verify(exactly = 0) { connection.close(any()) }
		tunnel.isPending shouldBe false
	}

	test("the proxy has to answer from when it is asked until it has opened the tunnel") {
		send("CONNECT", connection(hasArrived = false)) {
			tunnel.isPending shouldBe true
			BasicClassicHttpResponse(407)
		}
		tunnel.isPending shouldBe true

		tunnel.opened()
		shouldThrow<SocketException> { send("CONNECT", connection(hasArrived = false)) { throw SocketException() } }
		tunnel.isPending shouldBe true

		val broken = mockk<HttpClientConnection> { every { isDataAvailable(any()) } throws SocketException() }
		shouldThrow<SocketException> { send("CONNECT", broken, BasicClassicHttpResponse(200)) }
		tunnel.isPending shouldBe false
	}

	test("a request that is no CONNECT is none of the proxy's tunnel") {
		send("GET", connection(hasArrived = false)) {
			tunnel.isPending shouldBe false
			BasicClassicHttpResponse(200)
		}
	}

	test("an answer that opens no tunnel passes, whatever waits behind it") {
		listOf("CONNECT" to 407, "CONNECT" to 302, "GET" to 200, "POST" to 200).forEach { (method, status) ->
			withClue("$method $status") {
				val connection = connection(hasArrived = true)
				val answer = BasicClassicHttpResponse(status)

				send(method, connection, answer) shouldBeSameInstanceAs answer

				verify(exactly = 0) { connection.isDataAvailable(any()) }
				verify(exactly = 0) { connection.close(any()) }
			}
		}
	}
})
