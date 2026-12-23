package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.io.HttpClientConnection
import org.apache.hc.core5.http.message.BasicClassicHttpResponse
import kotlin.time.Duration
import kotlin.time.TestTimeSource

/**
 * Verifies that a [ProxyLoginRequestExecutor] lets a message with the proxy's login leave only with the
 * permission of the request's attempt, which learns the answer. The connection is a mock, so nothing is
 * sent.
 */
class ProxyLoginRequestExecutorTest : FunSpec({

	val login = ProxyLogin("proxy.example", 3128, "alice", Sensitive("proxy-secret"))

	/** What the connection was given to send, and the context it was sent in. */
	class Sent(val request: ClassicHttpRequest, val context: HttpClientContext)

	/** Send a request with [authorization] in the context of [attempt], to a connection that answers [status]. */
	fun send(attempt: ProxyLoginAttempt?, authorization: String?, status: Int = 200): Sent {
		val request = HttpGet("http://ca.example/").apply {
			authorization?.let { setHeader("Proxy-Authorization", it) }
		}
		val context = HttpClientContext.create()
		attempt?.let { context.setAttribute(ProxyLoginAttempt.ATTRIBUTE, it) }
		val connection = mockk<HttpClientConnection>(relaxed = true) {
			every { receiveResponseHeader() } returns BasicClassicHttpResponse(status)
		}

		ProxyLoginRequestExecutor().execute(request, connection, context).code shouldBe status

		verify(exactly = 1) { connection.sendRequestHeader(request) }
		return Sent(request, context)
	}

	test("a message without a login, or to a proxy without one, leaves as it is and is no concern of the guard") {
		val sent = send(ProxyLoginAttempt(login, mockk<ProxyLoginGuard>()), authorization = null, status = 407)

		sent.request.getFirstHeader("Proxy-Authorization").shouldBeNull()
		sent.context.requestConfig.shouldBeNull()
		send(attempt = null, "Basic YTpi").request.getFirstHeader("Proxy-Authorization").shouldNotBeNull()
	}

	test("a message with a Kerberos ticket leaves without the guard's permission and pins its scheme too") {
		val attempt = ProxyLoginAttempt(login, mockk<ProxyLoginGuard>())

		val sent = send(attempt, "Negotiate dG9rZW4=", status = 407)

		sent.request.getFirstHeader("Proxy-Authorization")?.value shouldBe "Negotiate dG9rZW4="
		sent.context.requestConfig.proxyPreferredAuthSchemes shouldBe listOf("Negotiate")
		attempt.schemes() shouldBe listOf("Negotiate")
	}

	test("a message with the login leaves with permission, pins the scheme and reports the answer") {
		mapOf(200 to ProxyLoginAdmission.GRANTED, 407 to ProxyLoginAdmission.PAUSED).forEach { (status, next) ->
			withClue(status) {
				val guard = ProxyLoginGuard(TestTimeSource(), patience = Duration.ZERO)
				val attempt = ProxyLoginAttempt(login, guard)

				val sent = send(attempt, "Digest username=\"alice\"", status)

				sent.request.getFirstHeader("Proxy-Authorization").shouldNotBeNull()
				sent.context.requestConfig.proxyPreferredAuthSchemes shouldBe listOf("Digest")
				attempt.close()
				guard.admit(login) shouldBe next
			}
		}
	}

	test("a message with a withheld login leaves without it") {
		val guard = ProxyLoginGuard(TestTimeSource())
		guard.admit(login)
		guard.refused(login)

		val sent = send(ProxyLoginAttempt(login, guard), "Basic YWxpY2U6cHJveHktc2VjcmV0", status = 407)

		sent.request.getFirstHeader("Proxy-Authorization").shouldBeNull()
	}
})
