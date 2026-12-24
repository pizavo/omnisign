package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.RouteInfo
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHost
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Verifies which failures a [ProxyConnectExec] puts down to the proxy. The rest of HttpClient's chain is a
 * function, so nothing is sent.
 */
class ProxyConnectExecTest : FunSpec({

	val proxy = HttpHost("http", "proxy.test", 3128)
	val http = HttpHost("http", "tsa.test", 80)
	val https = HttpHost("https", "tsa.test", 443)
	val proxied = listOf(
		HttpRoute(http, null, proxy, false),
		HttpRoute(https, null, proxy, true, RouteInfo.TunnelType.TUNNELLED, RouteInfo.LayerType.LAYERED),
	)
	val direct = listOf(HttpRoute(http), HttpRoute(https, null, true))

	val noConnection = listOf(
		ConnectException("Connection refused"),
		NoRouteToHostException("No route to host"),
		UnknownHostException("proxy.test: unknown"),
		ConnectTimeoutException("Connect timed out"),
	)
	val brokenConnection = listOf(
		SocketTimeoutException("Read timed out"),
		SocketException("Connection reset"),
		SSLException("handshake_failure"),
		IOException("Broken"),
	)

	/** Run a request on [route] through the step, with [rest] behind it, which gets the request's context. */
	fun execute(route: HttpRoute, rest: (HttpClientContext) -> ClassicHttpResponse): ClassicHttpResponse {
		val request = HttpGet("https://tsa.test/tsr")
		val context = HttpClientContext.create()
		val chain = mockk<ExecChain> { every { proceed(any(), any()) } answers { rest(context) } }
		return ProxyConnectExec().execute(request, ExecChain.Scope("test", route, request, mockk(), context), chain)
	}

	test("where the route has a proxy, a connection that did not come about is the proxy's, and says why") {
		proxied.forEach { route ->
			noConnection.forEach { failure ->
				withClue("$route, $failure") {
					val error = shouldThrow<ProxyUnreachableException> { execute(route) { throw failure } }

					error.message shouldBe "The proxy proxy.test:3128 could not be reached: ${failure.message}"
					error.cause shouldBeSameInstanceAs failure
				}
			}
		}
	}

	test("a failure without a message is named by its kind") {
		shouldThrow<ProxyUnreachableException> { execute(proxied.first()) { throw ConnectException() } }
			.message shouldBe "The proxy proxy.test:3128 could not be reached: ConnectException"
	}

	test("a connection to the proxy that broke later may be the server's doing, so its error stays as it is") {
		proxied.forEach { route ->
			brokenConnection.forEach { failure ->
				withClue("$route, $failure") {
					shouldThrow<IOException> { execute(route) { throw failure } } shouldBeSameInstanceAs failure
				}
			}
		}
	}

	test("a server reached directly keeps its own errors") {
		direct.forEach { route ->
			(noConnection + brokenConnection).forEach { failure ->
				withClue("$route, $failure") {
					shouldThrow<IOException> { execute(route) { throw failure } } shouldBeSameInstanceAs failure
				}
			}
		}
	}

	test("only a request that needs a tunnel says which proxy is asked for one, and to which server") {
		(proxied + direct).forEach { route ->
			withClue(route) {
				execute(route) { context ->
					if (route.isTunnelled) {
						ProxyTunnelAttempt.of(context).proxy shouldBe proxy
						ProxyTunnelAttempt.of(context).target shouldBe https
					} else {
						context.getAttribute(ProxyTunnelAttempt.ATTRIBUTE).shouldBeNull()
					}
					mockk()
				}
			}
		}
	}

	test("an answer passes unchanged") {
		(proxied + direct).forEach { route ->
			val answer = mockk<ClassicHttpResponse>()

			withClue(route) { execute(route) { answer } shouldBeSameInstanceAs answer }
		}
	}
})
