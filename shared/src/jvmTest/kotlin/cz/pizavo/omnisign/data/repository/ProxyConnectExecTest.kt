package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.RouteInfo
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecRuntime
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.impl.classic.RequestFailedException
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.NoHttpResponseException
import org.apache.hc.core5.http.ProtocolException
import java.io.IOException
import java.io.InterruptedIOException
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

	/**
	 * Run a request on [route], [aborted] or not, through the step, with [rest] behind it, which gets the
	 * request's context.
	 */
	fun execute(
		route: HttpRoute,
		aborted: Boolean = false,
		rest: (HttpClientContext) -> ClassicHttpResponse,
	): ClassicHttpResponse {
		val request = HttpGet("https://tsa.test/tsr")
		val context = HttpClientContext.create()
		val runtime = mockk<ExecRuntime> { every { isExecutionAborted } returns aborted }
		val chain = mockk<ExecChain> { every { proceed(any(), any()) } answers { rest(context) } }
		return ProxyConnectExec().execute(request, ExecChain.Scope("test", route, request, runtime, context), chain)
	}

	/** Fail with [failure] while the proxy has been asked for the tunnel and not opened it. */
	fun failWhilePending(failure: Exception): (HttpClientContext) -> ClassicHttpResponse = { context ->
		ProxyTunnelAttempt.of(context).asked()
		throw failure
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

	test("a connection that broke once the tunnel was up may be the server's doing, so its error stays as it is") {
		proxied.forEach { route ->
			(brokenConnection + HttpException("Invalid answer")).forEach { failure ->
				withClue("$route, $failure") {
					shouldThrow<Exception> {
						execute(route) { context ->
							if (route.isTunnelled) ProxyTunnelAttempt.of(context).apply { asked() }.opened()
							throw failure
						}
					} shouldBeSameInstanceAs failure
				}
			}
		}
	}

	test("one that broke before the proxy opened the tunnel is the proxy's, and tells whether it stayed silent") {
		mapOf(
			SocketTimeoutException("Read timed out") to "did not answer in time",
			SocketException("Connection reset by FORGED") to "gave no valid answer",
			NoHttpResponseException("tsa.test:443 failed to respond") to "gave no valid answer",
			ProtocolException("Invalid header: FORGED") to "gave no valid answer",
		).forEach { (failure, what) ->
			withClue(failure) {
				val error = shouldThrow<ProxyNoAnswerException> {
					execute(proxied.last(), rest = failWhilePending(failure))
				}

				error.message shouldBe
						"The proxy proxy.test:3128 $what when it was asked for a connection to tsa.test:443"
				error.cause shouldBeSameInstanceAs failure
			}
		}
	}

	test("a request cancelled while it waited for the proxy says that the proxy did not answer in time") {
		shouldThrow<ProxyNoAnswerException> {
			execute(proxied.last(), aborted = true, rest = failWhilePending(SocketException("Socket closed")))
		}.message shouldContain "did not answer in time"
	}

	test("one cancelled while it waited to log in keeps its error, and an unreachable proxy stays unreachable") {
		listOf(InterruptedIOException("cancelled"), RequestFailedException("Request aborted")).forEach { failure ->
			withClue(failure) {
				shouldThrow<IOException> {
					execute(proxied.last(), aborted = true, rest = failWhilePending(failure))
				} shouldBeSameInstanceAs failure
			}
		}
		noConnection.forEach { failure ->
			withClue(failure) {
				shouldThrow<ProxyUnreachableException> { execute(proxied.last(), rest = failWhilePending(failure)) }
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
