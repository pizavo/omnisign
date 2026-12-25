package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.Http2TestClient
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.routes.authRoutes
import cz.pizavo.omnisign.api.routes.logoutRoute
import cz.pizavo.omnisign.api.tlsSocket
import cz.pizavo.omnisign.api.withTlsTestServer
import cz.pizavo.omnisign.auth.HandoffCodeStore
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.auth.REFRESH_TOKEN_COOKIE
import cz.pizavo.omnisign.auth.RefreshTokenStore
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import java.io.IOException
import java.net.Socket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Verifies on Netty, over HTTP/2 with TLS and over HTTP/1.1, that no client can keep a request open by never ending its
 * body: each endpoint that takes a small body without a sign-in gives it up in time with `408 REQUEST_TOO_SLOW`, and
 * none of them takes it for a missing one, above all not `/auth/logout`, whose `204` says that the session is over.
 *
 * The stores of the refresh tokens and the hand-off codes are mocks that fail on any call a test does not expect.
 */
class SlowRequestBodyTest : FunSpec({

	val timeout = 30.seconds
	val limit = 1.seconds

	var refreshTokens = mockk<RefreshTokenStore>()
	val handoffCodes = mockk<HandoffCodeStore>()

	beforeTest { refreshTokens = mockk() }

	/**
	 * The endpoints that read a small body, behind the plugins that the server has around them, and a route `/length`
	 * that answers with the length of its body. The rest of a body may take [limit] to arrive after the answer.
	 */
	fun Application.smallBodiesApp(smallBodyTime: Duration = limit) {
		val apple = OidcProviderConfig(
			name = "apple",
			preset = SsoProviderPreset.APPLE,
			clientId = "com.example.omnisign",
			allowedEmailDomains = listOf("contoso.com"),
			scopes = listOf("openid", "email"),
		)
		configureUnreadBodies(limit)
		install(Koin) {
			modules(
				module {
					single<RefreshTokenStore> { refreshTokens }
					single<HandoffCodeStore> { handoffCodes }
				},
			)
		}
		configureSerialization()
		configureRequestBodyLimit(UPLOAD_LIMIT, smallBodyTime = smallBodyTime)
		configureStatusPages()
		install(Authentication) { bearer(JwtSessionService.AUTH_NAME_JWT) { authenticate { null } } }
		configureFormPostCallbacks(AuthConfig(enabled = true, providers = listOf(apple)))
		routing {
			authRoutes(AuthConfig(enabled = true, providers = emptyList()))
			logoutRoute(authEnabled = true)
			post("/length") { call.respondText(call.receiveText().length.toString()) }
		}
	}

	/** Check that the answer to a body that began [since] ago is the `408` for a body that is no upload. */
	fun String.shouldBeTooSlow(since: TimeSource.Monotonic.ValueTimeMark) {
		Json.decodeFromString<ApiError>(this).error shouldBe "REQUEST_TOO_SLOW"
		since.elapsedNow() shouldBeGreaterThanOrEqualTo limit
	}

	for (goesOn in listOf(false, true)) {
		val how = if (goesOn) "goes on for ever a byte at a time" else "stops before or after its first bytes"

		test("over HTTP/2 every endpoint gives up a small body that $how, and its stream ends") {
			withTlsTestServer({ smallBodiesApp() }) { port ->
				Http2TestClient(port).use { client ->
					coroutineScope {
						val started = TimeSource.Monotonic.markNow()
						val requests = SMALL_BODIES.flatMap { body ->
							listOf("", body.start).map { start ->
								val stream = client.post(body.path, body.headers.mapKeys { it.key.lowercase() })
								stream.send(start.encodeToByteArray())
								if (goesOn) sendForEver { stream.send(it) }
								"${body.path} with '$start'" to stream
							}
						}
						requests.forEach { (request, stream) ->
							withClue(request) {
								withTimeout(timeout) { stream.status.await() } shouldBe HttpStatusCode.RequestTimeout
								stream.body.await().decodeToString().shouldBeTooSlow(started)
								withTimeout(timeout) { stream.reset.await() } shouldBe 0
							}
						}
						coroutineContext[Job]!!.children.forEach { it.cancel() }
					}
				}
			}
		}

		test("over HTTP/1.1 every endpoint gives up a small body that $how, and its connection ends") {
			withTlsTestServer({ smallBodiesApp() }) { port ->
				coroutineScope {
					val started = TimeSource.Monotonic.markNow()
					val requests = SMALL_BODIES.flatMap { body ->
						listOf("", body.start).map { start ->
							val socket = tlsSocket(port, timeout)
							socket.sendHead(body, "Content-Length: ${UNREACHED_LENGTH}")
							socket.sendBytes(start.encodeToByteArray())
							if (goesOn) sendForEver { socket.sendBytes(it) }
							"${body.path} with '$start'" to socket
						}
					}
					requests.forEach { (request, socket) ->
						withClue(request) {
							socket.use {
								val answer = it.getInputStream().bufferedReader()
								val lines = generateSequence { answer.readLine() }
								val head = lines.takeWhile { line -> line.isNotEmpty() }.toList()
								head.first() shouldStartWith "HTTP/1.1 408 "
								head.filter { line -> line.startsWith("Set-Cookie", ignoreCase = true) }.shouldBeEmpty()
								val length = head.first { line -> line.startsWith("Content-Length", ignoreCase = true) }
									.substringAfter(": ").toInt()
								val content = buildString { repeat(length) { append(answer.read().toChar()) } }
								content.shouldBeTooSlow(started)
								runCatching { answer.read() }.getOrDefault(-1) shouldBe -1
								started.elapsedNow() shouldBeLessThan timeout
							}
						}
					}
					coroutineContext[Job]!!.children.forEach { it.cancel() }
				}
			}
		}
	}

	test("a chunked small body over HTTP/1.1 is given up as one that declares its length") {
		withTlsTestServer({ smallBodiesApp() }) { port ->
			tlsSocket(port, timeout).use { socket ->
				socket.sendHead(SMALL_BODIES.first(), "Transfer-Encoding: chunked")
				socket.sendBytes("1\r\n{\r\n".encodeToByteArray())

				socket.getInputStream().bufferedReader().readLine() shouldStartWith "HTTP/1.1 408 "
			}
		}
	}

	test("a small body that arrives in pieces but whole in time is taken as any other") {
		coEvery { refreshTokens.deleteLogin("held") } returns true
		withTlsTestServer({ smallBodiesApp(smallBodyTime = timeout) }) { port ->
			Http2TestClient(port).use { client ->
				val stream = client.post("/auth/logout", mapOf("content-type" to "application/json"))
				for (piece in listOf("{\"refresh", "Token\":", "\"held\"", "}")) {
					stream.send(piece.encodeToByteArray())
					delay(50.milliseconds)
				}
				stream.end()

				withTimeout(timeout) { stream.status.await() } shouldBe HttpStatusCode.NoContent
			}
		}
		coVerify(exactly = 1) { refreshTokens.deleteLogin("held") }
	}

	test("an upload may take longer than a small body") {
		withTlsTestServer({ smallBodiesApp() }) { port ->
			Http2TestClient(port).use { client ->
				val stream = client.post("/length", mapOf("content-type" to "multipart/form-data; boundary=a"))
				stream.send(ByteArray(1_000))
				delay(limit * 2)
				stream.send(ByteArray(1_000), last = true)

				withTimeout(timeout) { stream.body.await() }.decodeToString() shouldBe "2000"
			}
		}
	}

	test("an endpoint that does not read the body of a request does not wait for it") {
		withTlsTestServer({ smallBodiesApp(smallBodyTime = timeout * 10) }) { port ->
			Http2TestClient(port).use { client ->
				val stream = client.post("/auth/logout", mapOf("content-type" to "text/plain"))
				stream.send(ByteArray(1_000))

				withTimeout(timeout) { stream.status.await() } shouldBe HttpStatusCode.NoContent
			}
		}
	}
}) {

	/**
	 * A small body that an endpoint reads, and that never ends.
	 *
	 * @property path The endpoint.
	 * @property headers The request's headers: the body's type, and a refresh cookie, which must not stand in for it.
	 * @property start What of the body arrives.
	 */
	private data class SmallBody(val path: String, val headers: Map<String, String>, val start: String)

	private companion object {

		/** The most that the test application takes of an upload, in bytes. */
		const val UPLOAD_LIMIT = 1024L * 1024

		/** The length that a body over HTTP/1.1 declares, more than ever arrives of it. */
		const val UNREACHED_LENGTH = 10_000

		/** The headers of a JSON body, and the refresh cookie a browser may send with it. */
		val JSON_HEADERS = mapOf("Content-Type" to "application/json", "Cookie" to "$REFRESH_TOKEN_COOKIE=held")

		/** The headers of the form that Apple posts. */
		val FORM_HEADERS = mapOf("Content-Type" to "application/x-www-form-urlencoded")

		/** A body for each endpoint that reads a small one. */
		val SMALL_BODIES = listOf(
			SmallBody("/auth/logout", JSON_HEADERS, "{\"refreshToken\":\"held"),
			SmallBody("/auth/refresh", JSON_HEADERS, "{\"refreshToken\":\"held"),
			SmallBody("/auth/exchange", JSON_HEADERS, "{\"code\":\"c1\",\"codeVerifier\":\"v1"),
			SmallBody("/auth/callback/apple", FORM_HEADERS, "code=c1&state=s1"),
		)

		/** Send the head of a `POST` request with [body], whose length [framing] tells. */
		fun Socket.sendHead(body: SmallBody, framing: String) {
			val headers = body.headers.map { (name, value) -> "$name: $value\r\n" }.joinToString("")
			sendBytes("POST ${body.path} HTTP/1.1\r\nHost: 127.0.0.1\r\n$headers$framing\r\n\r\n".encodeToByteArray())
		}

		/** Send [bytes] now. */
		fun Socket.sendBytes(bytes: ByteArray) {
			getOutputStream().run {
				write(bytes)
				flush()
			}
		}

		/** Go on calling [send] with one byte at a time until the job is cancelled or a call fails. */
		fun CoroutineScope.sendForEver(send: (ByteArray) -> Unit): Job = launch(Dispatchers.IO) {
			try {
				while (isActive) {
					send("x".encodeToByteArray())
					delay(50.milliseconds)
				}
			} catch (_: IOException) {
			}
		}
	}
}
