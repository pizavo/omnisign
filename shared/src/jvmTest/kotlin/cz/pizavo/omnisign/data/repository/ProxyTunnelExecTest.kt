package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.RouteInfo
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHost

/**
 * Verifies what a [ProxyTunnelExec] makes of an answer at each of its positions. The steps stand behind
 * each other as in a [ProxyAuthDataLoader], and the rest of HttpClient's chain is a function, so nothing
 * is sent.
 */
class ProxyTunnelExecTest : FunSpec({

	val proxy = HttpHost("http", "proxy.test", 3128)
	val tunnelled = HttpRoute(
		HttpHost("https", "tsa.test", 443),
		null,
		proxy,
		true,
		RouteInfo.TunnelType.TUNNELLED,
		RouteInfo.LayerType.LAYERED,
	)
	val statuses = listOf(200, 204, 302, 307, 400, 401, 403, 407, 429, 502, 503)

	/** A response with [status]. */
	fun response(status: Int) = mockk<ClassicHttpResponse>(relaxed = true) { every { code } returns status }

	/** Run a request on [route] in [context] through the step at [position], and [rest] behind it. */
	fun execute(
		position: ProxyTunnelExec.Position,
		route: HttpRoute = tunnelled,
		context: HttpClientContext = HttpClientContext.create(),
		rest: () -> ClassicHttpResponse,
	): ClassicHttpResponse {
		val request = HttpGet("https://tsa.test/tsr")
		val chain = mockk<ExecChain> { every { proceed(any(), any()) } answers { rest() } }
		return ProxyTunnelExec(position)
			.execute(request, ExecChain.Scope("test", route, request, mockk(relaxed = true), context), chain)
	}

	/** Run a request in [context] through the step in front of the connection, with [answer] for the `CONNECT`. */
	fun connect(context: HttpClientContext, answer: ClassicHttpResponse) =
		execute(ProxyTunnelExec.Position.BEFORE_CONNECT, context = context) { answer }

	/** Run a request in [context] through both steps next to the connection, with [answer] out of the tunnel. */
	fun passTunnel(context: HttpClientContext, answer: ClassicHttpResponse) =
		execute(ProxyTunnelExec.Position.BEFORE_CONNECT, context = context) {
			execute(ProxyTunnelExec.Position.IN_TUNNEL, context = context) { answer }
		}

	test("an answer to the CONNECT is closed and ends the request, except a 407, which the login step judges") {
		statuses.forEach { status ->
			withClue(status) {
				val answer = response(status)
				val context = HttpClientContext.create()

				if (status == 407) {
					connect(context, answer) shouldBeSameInstanceAs answer
					verify(exactly = 0) { answer.close() }
				} else {
					val refusal = shouldThrow<ProxyTunnelRefusedException> { connect(context, answer) }

					refusal.status shouldBe status
					refusal.message shouldBe "The proxy proxy.test:3128 did not open a connection to tsa.test:443, " +
							"but answered with the HTTP status $status"
					verify(exactly = 1) { answer.close() }
				}
			}
		}
	}

	test("a 407 to the CONNECT that the login step lets through ends the request in front of it") {
		val answer = response(407)
		val context = HttpClientContext.create()

		val refusal = shouldThrow<ProxyTunnelRefusedException> {
			execute(ProxyTunnelExec.Position.BEFORE_LOGIN, context = context) { connect(context, answer) }
		}

		refusal.status shouldBe 407
		verify(exactly = 1) { answer.close() }
	}

	test("what comes out of the tunnel is the answer, whatever its status") {
		statuses.forEach { status ->
			withClue(status) {
				val answer = response(status)
				val context = HttpClientContext.create()

				execute(ProxyTunnelExec.Position.BEFORE_LOGIN, context = context) {
					passTunnel(context, answer)
				} shouldBeSameInstanceAs answer

				verify(exactly = 0) { answer.close() }
			}
		}
	}

	test("an answer to the CONNECT of another tunnel is not the server's, although the first one was up") {
		listOf(302, 407).forEach { status ->
			withClue(status) {
				val context = HttpClientContext.create()

				shouldThrow<ProxyTunnelRefusedException> {
					execute(ProxyTunnelExec.Position.BEFORE_LOGIN, context = context) {
						passTunnel(context, response(401))
						connect(context, response(status))
					}
				}.status shouldBe status
			}
		}
	}

	test("a request in a context where an earlier one had a tunnel starts without it") {
		val context = HttpClientContext.create()
		passTunnel(context, response(302))

		shouldThrow<ProxyTunnelRefusedException> {
			execute(ProxyTunnelExec.Position.BEFORE_LOGIN, context = context) { response(502) }
		}
	}

	test("a request without a tunnel passes at every position, its answer untouched") {
		listOf(
			HttpRoute(HttpHost("https", "tsa.test", 443), null, true),
			HttpRoute(HttpHost("http", "tsa.test", 80)),
			HttpRoute(HttpHost("http", "tsa.test", 80), null, proxy, false),
		).forEach { route ->
			ProxyTunnelExec.Position.entries.forEach { position ->
				statuses.forEach { status ->
					withClue("$route, $position, $status") {
						val answer = response(status)

						execute(position, route) { answer } shouldBeSameInstanceAs answer

						verify(exactly = 0) { answer.close() }
					}
				}
			}
		}
	}
})
