package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.RouteInfo
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecRuntime
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.impl.auth.BasicAuthCache
import org.apache.hc.client5.http.impl.auth.BasicScheme
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.message.BasicClassicHttpResponse
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.time.Duration
import kotlin.time.TestTimeSource

/**
 * Verifies which requests a [ProxyLoginExec] gives an attempt, and what it makes of the end of one. The
 * rest of HttpClient's chain is a mock, so nothing is sent.
 */
class ProxyLoginExecTest : FunSpec({

	val proxy = HttpHost("http", "proxy.example", 3128)
	val login = ProxyLogin("proxy.example", 3128, "alice", Sensitive("proxy-secret"))
	val http = HttpRoute(HttpHost("http", "ca.example", 80), null, proxy, false)
	val https = HttpRoute(
		HttpHost("https", "ca.example", 443),
		null,
		proxy,
		true,
		RouteInfo.TunnelType.TUNNELLED,
		RouteInfo.LayerType.LAYERED,
	)
	val httpWithoutLogin = HttpRoute(http.targetHost, null, HttpHost("http", "other.example", 3128), false)

	/** A guard that lets every request through at once unless the login is paused or doubtful. */
	fun newGuard() = ProxyLoginGuard(TestTimeSource(), patience = Duration.ZERO)

	/**
	 * Run a request on [route] through a [ProxyLoginExec] with [guard] and [login], or through [step], in
	 * [context] and with [runtime], where [answer] stands for the rest of the chain.
	 */
	fun execute(
		guard: ProxyLoginGuard,
		context: HttpClientContext = HttpClientContext.create(),
		route: HttpRoute = http,
		documentNamesServer: Boolean = false,
		runtime: ExecRuntime = mockk { every { isExecutionAborted } returns false },
		step: ProxyLoginExec = ProxyLoginExec(listOf(login), guard, documentNamesServer),
		answer: (ProxyLoginAttempt?) -> ClassicHttpResponse,
	): ClassicHttpResponse {
		val request = HttpGet("http://ca.example/")
		val chain = mockk<ExecChain> {
			every { proceed(any(), any()) } answers { answer(ProxyLoginAttempt.of(context)) }
		}
		return step.execute(request, ExecChain.Scope("test", route, request, runtime, context), chain)
	}

	/** A response with [status]. */
	fun response(status: Int) = mockk<ClassicHttpResponse>(relaxed = true) { every { code } returns status }

	/** Send the login in [scheme] with this attempt and have it answered with [status]. */
	fun ProxyLoginAttempt?.sendAndGet(status: Int, scheme: String = "Basic"): ClassicHttpResponse {
		this.shouldNotBeNull().send(scheme) shouldBe true
		answered(BasicClassicHttpResponse(status))
		return response(status)
	}

	test("a request that reaches its server directly, or through a proxy without a login, has no attempt") {
		mapOf(HttpRoute(http.targetHost) to 407, httpWithoutLogin to 200).forEach { (route, status) ->
			withClue(route) {
				val answer = response(status)

				execute(newGuard(), route = route) { attempt ->
					attempt.shouldBeNull()
					answer
				} shouldBeSameInstanceAs answer
			}
		}
	}

	test("a 407 over http from a proxy without a login is an error that names the proxy") {
		val answer = response(407)

		val refusal = shouldThrow<ProxyLoginRequiredException> {
			execute(newGuard(), route = httpWithoutLogin) { answer }
		}

		refusal.message shouldBe
				"The proxy other.example:3128 asks for a login, and OmniSign has none that it accepts"
		verify { answer.close() }
	}

	test("such a 407 goes on to the caller where the server may have sent it, and after a tunnel was refused") {
		val throughTunnel = HttpRoute(
			https.targetHost,
			null,
			httpWithoutLogin.proxyHost,
			true,
			RouteInfo.TunnelType.TUNNELLED,
			RouteInfo.LayerType.LAYERED,
		)
		mapOf(httpWithoutLogin to true, throughTunnel to false).forEach { (route, documentNamesServer) ->
			withClue(route) {
				val answer = response(407)

				execute(newGuard(), route = route, documentNamesServer = documentNamesServer) { answer } shouldBeSameInstanceAs
						answer
			}
		}
	}

	test("a final 407 to the login is an error that names the reason, and pauses the login") {
		val guard = newGuard()
		val answer = response(407)

		val refusal = shouldThrow<ProxyLoginRefusedException> {
			execute(guard) { attempt ->
				attempt.sendAndGet(407)
				answer
			}
		}

		refusal.message shouldContain "The proxy proxy.example:3128 refused the username and password of 'alice'"
		verify { answer.close() }
		guard.admit(login) shouldBe ProxyLoginAdmission.PAUSED
	}

	test("any other answer goes on to the caller, and so does a 407 that is no verdict on the login") {
		val guard = newGuard()

		execute(guard) { attempt -> attempt.sendAndGet(502) }.code shouldBe 502
		execute(guard) { response(407) }.code shouldBe 407

		guard.admit(login) shouldBe ProxyLoginAdmission.GRANTED
	}

	test("a refusal is recorded even when the request then fails otherwise") {
		val guard = newGuard()

		shouldThrow<IOException> {
			execute(guard) { attempt ->
				attempt.sendAndGet(407)
				throw IOException("Connection reset")
			}
		}

		guard.admit(login) shouldBe ProxyLoginAdmission.PAUSED
	}

	test("a request that ends without a verdict on the login says so, however it ends") {
		mapOf<String, () -> ClassicHttpResponse>(
			"an answer" to { response(200) },
			"a 407" to { response(407) },
			"a broken connection" to { throw IOException("Connection reset") },
		).forEach { (end, answer) ->
			withClue(end) {
				val guard = spyk(newGuard())

				runCatching {
					execute(guard) { attempt ->
						attempt?.credentialsFor("Basic").shouldNotBeNull()
						answer()
					}
				}

				verify(exactly = 1) { guard.undecided(login) }
			}
		}
	}

	test("a 407 may be the server's own only where a document names it and no tunnel leads to it") {
		mapOf(
			(http to true) to ProxyLoginAdmission.DOUBTFUL,
			(https to true) to ProxyLoginAdmission.PAUSED,
			(http to false) to ProxyLoginAdmission.PAUSED,
		).forEach { (request, next) ->
			withClue(request) {
				val (route, documentNamesServer) = request
				val guard = newGuard()

				shouldThrow<ProxyLoginRefusedException> {
					execute(guard, route = route, documentNamesServer = documentNamesServer) { it.sendAndGet(407) }
				}

				guard.admit(login, mayBeRelayed = true) shouldBe next
			}
		}
	}

	test("after a redirect over http the proxy is answered in the scheme it was answered in before, and in no other") {
		listOf(http, https).forEach { before ->
			withClue(before) {
				val guard = newGuard()
				val step = ProxyLoginExec(listOf(login), guard)
				fun schemesOn(route: HttpRoute): List<String> {
					var schemes = emptyList<String>()
					execute(guard, route = route, step = step) { attempt ->
						schemes = attempt.shouldNotBeNull().schemes()
						response(200)
					}
					return schemes
				}
				schemesOn(http).size shouldBe 4

				execute(guard, route = before, step = step) { it.sendAndGet(200) }

				schemesOn(http) shouldBe listOf("Basic")
				schemesOn(http) shouldBe listOf("Basic")
				schemesOn(https).size shouldBe 4
			}
		}
	}

	test("over http, a scheme that hides the password gives way neither to Basic nor to another one") {
		mapOf(
			listOf("NTLM", "Basic") to "NTLM",
			listOf("Basic", "NTLM") to "NTLM",
			listOf("Digest", "NTLM") to "Digest",
		).forEach { (tunnels, expected) ->
			withClue(tunnels) {
				val guard = newGuard()
				val step = ProxyLoginExec(listOf(login), guard)

				tunnels.forEach { scheme ->
					execute(guard, route = https, step = step) { it.sendAndGet(200, scheme) }
				}

				execute(guard, step = step) { attempt ->
					attempt.shouldNotBeNull().schemes() shouldBe listOf(expected)
					attempt.send("Basic") shouldBe false
					response(200)
				}
			}
		}
	}

	test("a request for the address of a proxy with a login starts without the logins HttpClient keeps") {
		val proxyAddress = HttpHost("http", "PROXY.example", 3128)
		listOf(
			HttpRoute(proxyAddress, null, proxy, false) to false,
			HttpRoute(proxyAddress, null, HttpHost("http", "other.example", 3128), false) to false,
			HttpRoute(proxyAddress) to false,
			http to true,
		).forEach { (route, keepsLogins) ->
			withClue(route) {
				val kept = BasicScheme().apply {
					initPreemptive(UsernamePasswordCredentials("alice", "proxy-secret".toCharArray()))
				}
				val context = HttpClientContext.create().apply {
					resetAuthExchange(proxy, kept)
					authCache = BasicAuthCache().apply { put(proxy, kept) }
				}

				execute(newGuard(), context, route) {
					(proxy in context.authExchanges) shouldBe keepsLogins
					(context.authCache.get(proxy) != null) shouldBe keepsLogins
					response(200)
				}
			}
		}
	}

	test("a request for the proxy's own address does not get the login") {
		listOf(
			HttpRoute(HttpHost("http", "PROXY.example", 3128), null, proxy, false) to false,
			HttpRoute(HttpHost("http", "proxy.example", 80), null, proxy, false) to true,
			http to true,
		).forEach { (route, getsLogin) ->
			withClue(route) {
				execute(newGuard(), route = route) { attempt ->
					(attempt.shouldNotBeNull().credentialsFor("Basic") != null) shouldBe getsLogin
					response(401)
				}.code shouldBe 401
			}
		}
	}

	test("a request that is cancelled does not get the login") {
		val runtime = mockk<ExecRuntime> { every { isExecutionAborted } returns true }

		shouldThrow<InterruptedIOException> {
			execute(newGuard(), runtime = runtime) { it.sendAndGet(200) }
		}
	}

	test("the attempt leaves the context at the end of the request") {
		val context = HttpClientContext.create()

		execute(newGuard(), context) { it.sendAndGet(200) }

		ProxyLoginAttempt.of(context).shouldBeNull()
	}
})
