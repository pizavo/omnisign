package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.data.repository.OutboundHttpCall
import cz.pizavo.omnisign.data.repository.OutboundHttpClient
import cz.pizavo.omnisign.data.repository.OutboundHttpRequest
import cz.pizavo.omnisign.data.repository.OutboundHttpResponse
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.call.UnsupportedContentTypeException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.parameters
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that an [OutboundHttpEngine] hands a request of Ktor's over to the [OutboundHttpClient] and the answer
 * back, both whole, and that a request that runs out of time or loses its caller ends at once, blaming the proxy
 * where the call says that it still waited for it.
 *
 * The [OutboundHttpClient] is a mock, so nothing is sent.
 */
@OptIn(InternalAPI::class)
class OutboundHttpEngineTest : FunSpec({

	val answer = OutboundHttpResponse(200, "OK", listOf("Content-Type" to "text/plain"), "answer".encodeToByteArray())

	/** A Ktor client over the engine, which hands its requests to [client]. */
	fun ktorClient(client: OutboundHttpClient, requestTimeout: Long = 20_000) =
		HttpClient(OutboundHttpEngine(client)) {
			install(HttpTimeout) {
				requestTimeoutMillis = requestTimeout
				connectTimeoutMillis = 5_000
				socketTimeoutMillis = 10_000
			}
		}

	/** An [OutboundHttpClient] that sends its requests with [call]. */
	fun clientOf(call: OutboundHttpCall) = mockk<OutboundHttpClient> { every { newCall(any()) } returns call }

	/**
	 * A call that waits for [released], for 20 seconds at most, after it said that it [started], and blames
	 * [proxyFailure] when it is cancelled.
	 */
	fun waitingCall(
		started: CompletableDeferred<Unit>,
		released: CountDownLatch,
		proxyFailure: OutboundProxyException?,
	) = mockk<OutboundHttpCall> {
		every { execute() } answers {
			started.complete(Unit)
			released.await(20, TimeUnit.SECONDS)
			answer
		}
		every { cancel() } returns proxyFailure
	}

	test("hands over the method, the URL without a login in it, the headers, the body and the time limits") {
		val sent = slot<OutboundHttpRequest>()
		val client = mockk<OutboundHttpClient> {
			every { newCall(capture(sent)) } returns mockk { every { execute() } returns answer }
		}

		ktorClient(client).submitForm(
			"https://user:password@idp.test/token?tenant=a%2Fb",
			parameters { append("code", "a b") },
		) { bearerAuth("token") }

		sent.captured.run {
			method shouldBe "POST"
			url shouldBe "https://idp.test/token?tenant=a%2Fb"
			headers shouldContain ("Authorization" to "Bearer token")
			headers shouldContain ("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8")
			headers.map { it.first } shouldNotContain "Content-Length"
			body.shouldNotBeNull().decodeToString() shouldBe "code=a+b"
			connectTimeoutMillis shouldBe 5_000
			responseTimeoutMillis shouldBe 10_000
			followsRedirects shouldBe false
		}
	}

	test("hands over a request without a body or time limits") {
		val sent = slot<OutboundHttpRequest>()
		val client = mockk<OutboundHttpClient> {
			every { newCall(capture(sent)) } returns mockk { every { execute() } returns answer }
		}

		HttpClient(OutboundHttpEngine(client)).get("https://idp.test/userinfo")

		sent.captured.run {
			method shouldBe "GET"
			body.shouldBeNull()
			connectTimeoutMillis shouldBe Int.MAX_VALUE
			responseTimeoutMillis shouldBe Int.MAX_VALUE
		}
	}

	test("hands back the status, the headers and the body, whatever the status") {
		val refusal = OutboundHttpResponse(
			status = 418,
			reason = "Short and stout",
			headers = listOf("X-Reason" to "a", "X-Reason" to "b"),
			body = "refused".encodeToByteArray(),
		)

		val response = ktorClient(clientOf(mockk { every { execute() } returns refusal })).get("https://idp.test/")

		response.status shouldBe HttpStatusCode(418, "Short and stout")
		response.status.description shouldBe "Short and stout"
		response.headers.getAll("X-Reason") shouldBe listOf("a", "b")
		response.bodyAsText() shouldBe "refused"
	}

	test("fails as the call does") {
		val call = mockk<OutboundHttpCall> { every { execute() } throws OutboundProxyException("The proxy is down") }

		shouldThrow<OutboundProxyException> { ktorClient(clientOf(call)).get("https://idp.test/") }
			.message shouldBe "The proxy is down"
	}

	test("refuses a body that is written piece by piece") {
		val client = mockk<OutboundHttpClient>()

		shouldThrow<UnsupportedContentTypeException> {
			ktorClient(client).post("https://idp.test/") {
				setBody(object : OutgoingContent.ReadChannelContent() {
					override fun readFrom(): ByteReadChannel = ByteReadChannel("piece")
				})
			}
		}

		verify(exactly = 0) { client.newCall(any()) }
	}

	test("a request that runs out of time ends at once, and blames the proxy it still waited for") {
		val released = CountDownLatch(1)
		val call = waitingCall(CompletableDeferred(), released, OutboundProxyException("The proxy stays silent"))
		try {
			withTimeout(10.seconds) {
				shouldThrow<OutboundProxyException> {
					ktorClient(clientOf(call), requestTimeout = 300).get("https://idp.test/")
				}.message shouldBe "The proxy stays silent"
			}
		} finally {
			released.countDown()
		}
		verify(exactly = 1) { call.cancel() }
	}

	test("a request that runs out of time says so when the proxy had no part in it") {
		val released = CountDownLatch(1)
		val call = waitingCall(CompletableDeferred(), released, proxyFailure = null)
		try {
			withTimeout(10.seconds) {
				shouldThrow<HttpRequestTimeoutException> {
					ktorClient(clientOf(call), requestTimeout = 300).get("https://idp.test/")
				}
			}
		} finally {
			released.countDown()
		}
		verify(exactly = 1) { call.cancel() }
	}

	test("a request whose caller goes away is cancelled, and blames nobody") {
		val started = CompletableDeferred<Unit>()
		val released = CountDownLatch(1)
		val call = waitingCall(started, released, OutboundProxyException("The proxy stays silent"))
		val data = HttpRequestBuilder().apply { url("https://idp.test/") }.build()
		try {
			withContext(Dispatchers.Default) {
				withTimeout(10.seconds) {
					val failure = CompletableDeferred<Throwable>()
					val request = launch {
						runCatching { OutboundHttpEngine(clientOf(call)).execute(data) }.onFailure(failure::complete)
					}
					started.await()
					request.cancel(CancellationException("The browser is gone"))

					failure.await().shouldBeInstanceOf<CancellationException>()
				}
			}
		} finally {
			released.countDown()
		}
		verify(exactly = 1, timeout = 10_000) { call.cancel() }
	}
})
