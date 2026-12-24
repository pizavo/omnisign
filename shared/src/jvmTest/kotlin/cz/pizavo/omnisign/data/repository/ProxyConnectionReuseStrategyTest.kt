package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.message.BasicClassicHttpRequest
import org.apache.hc.core5.http.message.BasicClassicHttpResponse

/**
 * Verifies that a [ProxyConnectionReuseStrategy] gives up a connection HttpClient would keep only when a
 * `CONNECT` on it was answered with the first request for a login.
 */
class ProxyConnectionReuseStrategyTest : FunSpec({

	/** Whether the connection is kept after a request with [method] and [login] was answered with [status]. */
	fun keeps(method: String, login: String?, status: Int, vararg headers: Pair<String, String>): Boolean {
		val request = BasicClassicHttpRequest(method, HttpHost("https", "tsa.test", 443), "tsa.test:443")
			.apply { login?.let { setHeader("Proxy-Authorization", it) } }
		val response = BasicClassicHttpResponse(status).apply {
			setHeader("Content-Length", "0")
			headers.forEach { (name, value) -> setHeader(name, value) }
		}
		return ProxyConnectionReuseStrategy().keepAlive(request, response, HttpClientContext.create())
	}

	test("the connection on which a CONNECT was asked for a login is given up, even when the proxy keeps it") {
		keeps("CONNECT", login = null, status = 407) shouldBe false
		keeps("CONNECT", login = null, status = 407, "Connection" to "keep-alive") shouldBe false
	}

	test("any other connection is kept, as HttpClient does") {
		listOf(
			Triple("CONNECT", "NTLM dHlwZTE=", 407),
			Triple("CONNECT", null, 200),
			Triple("CONNECT", "Basic YTpi", 200),
			Triple("GET", null, 407),
			Triple("GET", "Basic YTpi", 407),
			Triple("POST", null, 200),
		).forEach { (method, login, status) ->
			withClue("$method with $login answered with $status") { keeps(method, login, status) shouldBe true }
		}
	}

	test("one the proxy says it closes is given up, as HttpClient does") {
		keeps("CONNECT", login = "NTLM dHlwZTE=", status = 407, "Connection" to "close") shouldBe false
		keeps("GET", login = null, status = 200, "Connection" to "close") shouldBe false
	}
})
