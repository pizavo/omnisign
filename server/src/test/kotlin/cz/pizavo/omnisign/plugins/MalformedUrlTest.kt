package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.auth.REFRESH_TOKEN_COOKIE
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.auth.loginFlowCookieName
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.RateLimitConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.headersOf
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.engine.defaultEnginePipeline
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.TestApplicationCall
import io.ktor.server.testing.testApplication
import io.ktor.util.pipeline.execute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.Socket
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a request with a malformed `%` in its path, its query or one of the server's cookies is a mistake of
 * the request, answered with `400` and one short line in the log, on the public routes, on those a server with
 * authentication on protects and under `/auth`; and that neither the answer nor the log repeats the URL or the cookie,
 * which can hold an authorization code, a `state` or a refresh token.
 *
 * Ktor's test client cannot send such a URL, since it decodes the URL itself, so the calls are given to the pipeline
 * through which Ktor's engines call the running application. One test sends them to a Netty server on the loopback
 * address instead. The identity provider is a mock engine, and the sessions database a temporary file.
 */
class MalformedUrlTest : FunSpec({

	val idp = "https://idp.example"
	val app = "https://app.example.com"
	val secret = "SECRET"
	val sessionsDb = tempdir().resolve("sessions.db")
	val badRequest = "BAD_REQUEST"
	val malformedCookie = "A cookie of the request is not URL-encoded correctly"

	val urls = listOf(
		HttpMethod.Get to "/api/v1/health?token=$secret&x=%zz",
		HttpMethod.Get to "/api/v1/capabilities?token=$secret&x=%",
		HttpMethod.Get to "/api/v1/config/resolved?profile=%zz&token=$secret",
		HttpMethod.Get to "/api/v1/config/profiles/%zz?token=$secret",
		HttpMethod.Post to "/api/v1/validate?token=$secret%zz",
		HttpMethod.Get to "/auth/login?token=$secret&%zz=x",
		HttpMethod.Post to "/auth/refresh?token=$secret%zz",
		HttpMethod.Get to "/auth/callback/%zz?code=$secret&state=$secret",
	)

	val loginUrls = listOf(
		HttpMethod.Get to "/auth/redirect/idp?returnTo=%zz&handoffChallenge=$secret",
		HttpMethod.Get to "/auth/callback/idp?code=$secret&state=%zz",
	)

	beforeSpec { System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath) }

	afterSpec { System.clearProperty(SESSIONS_DB_FILE_PROPERTY) }

	/** An identity provider that answers a request for tokens with the form [tokens]. */
	fun identityProvider(tokens: String) = MockEngine { request ->
		when (request.url.toString()) {
			"$idp/.well-known/openid-configuration" -> respond(
				"""
				{"issuer":"$idp","authorization_endpoint":"$idp/authorize","token_endpoint":"$idp/token",
				 "userinfo_endpoint":"$idp/userinfo","jwks_uri":"$idp/jwks"}
				""".trimIndent(),
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
			)

			"$idp/token" -> respond(
				tokens,
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString()),
			)

			else -> respondError(HttpStatusCode.InternalServerError)
		}
	}

	/**
	 * Install the server on this application, with authentication on or off, as [auth] says, and with
	 * [provider] to sign users in through.
	 */
	fun Application.installServer(auth: Boolean, provider: MockEngine) = module(
		ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			auth = AuthConfig(
				enabled = auth,
				providers = listOf(
					OidcProviderConfig(
						name = "idp",
						clientId = "client-id",
						discoveryUrl = "$idp/.well-known/openid-configuration",
						allowedEmailDomains = listOf("*"),
					),
				),
				oauthStateSecret = "oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive(),
				allowedRedirectUris = listOf("$app/"),
			),
			operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
			cors = CorsConfig(allowedOrigins = listOf(app)),
			rateLimiting = RateLimitConfig(),
		),
		ServerSecrets(
			jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = mapOf("idp" to "client-secret".sensitive()),
		),
		provider,
	)

	/** Run [block] on the server [installServer] installs, called without a network. */
	fun serve(
		auth: Boolean,
		provider: MockEngine = identityProvider("access_token=t&token_type=Bearer"),
		block: suspend ApplicationTestBuilder.(Application) -> Unit,
	) = testApplication {
		lateinit var server: Application
		application {
			installServer(auth, provider)
			server = this
		}
		startApplication()
		block(server)
	}

	/** Have this application answer a request for [uri], sent as it is written, with [headers]. */
	suspend fun Application.answer(
		method: HttpMethod,
		uri: String,
		vararg headers: Pair<String, String>,
	): TestApplicationCall {
		val call = TestApplicationCall(this, coroutineContext = Dispatchers.IO)
		call.request.method = method
		call.request.uri = uri
		headers.forEach { (name, value) -> call.request.addHeader(name, value) }
		defaultEnginePipeline(environment.config, developmentMode).execute(call)
		return call
	}

	/** Check that a request answered with [status] and [body] was refused with [message], repeating nothing of it. */
	fun shouldBeRefused(status: Int?, body: String, message: String) {
		body shouldNotContain secret
		status shouldBe HttpStatusCode.BadRequest.value
		Json.decodeFromString<ApiError>(body) shouldBe ApiError(error = badRequest, message = message)
	}

	/** Check that [call] was refused with [message]. */
	fun shouldBeRefused(call: TestApplicationCall, message: String) = shouldBeRefused(
		call.response.status()?.value,
		call.response.byteContent.shouldNotBeNull().decodeToString(),
		message,
	)

	/** Send a request for [uri], as it is written, to the server on [port] of this machine, and return the answer. */
	suspend fun send(port: Int, method: HttpMethod, uri: String, vararg headers: Pair<String, String>): String =
		withContext(Dispatchers.IO) {
			Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
				socket.soTimeout = 10.seconds.inWholeMilliseconds.toInt()
				val lines = listOf("${method.value} $uri HTTP/1.1", "Host: localhost", "Connection: close") +
					"Content-Length: 0" + headers.map { (name, value) -> "$name: $value" }
				socket.getOutputStream().write(lines.joinToString("\r\n", postfix = "\r\n\r\n").encodeToByteArray())
				socket.getInputStream().readAllBytes().decodeToString()
			}
		}

	/** Check that [answer], as it came over the network, refuses its request with [message]. */
	fun shouldBeRefused(answer: String, message: String) = shouldBeRefused(
		answer.substringAfter(' ').substringBefore(' ').toIntOrNull(),
		answer.substringAfter("\r\n\r\n"),
		message,
	)

	/**
	 * Run [request], and check that the server logs one line about it, a warning with [message], beside its access
	 * line, and nothing of the request's secrets.
	 */
	suspend fun shouldLogOnly(message: String, request: suspend () -> Unit) {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
		root.addAppender(appender)
		try {
			request()
			eventually(5.seconds) { appender.list.count { " | id=" in it.formattedMessage } shouldBe 1 }
		} finally {
			root.detachAppender(appender)
		}
		val line = appender.list.single { it.loggerName.startsWith("cz.pizavo.omnisign") }
		line.formattedMessage shouldBe "$badRequest: $message"
		line.level shouldBe Level.WARN
		for (event in appender.list) {
			event.formattedMessage shouldNotContain secret
			event.throwableProxy.shouldBeNull()
		}
	}

	/** Begin a login and return its `state`. */
	suspend fun ApplicationTestBuilder.beginLogin(): String {
		val redirect = createClient { followRedirects = false }.get("/auth/redirect/idp")
		return Url(redirect.headers[HttpHeaders.Location].shouldNotBeNull()).parameters["state"].shouldNotBeNull()
	}

	test("a malformed % in the path or the query is answered 400 and logged in one line, without the URL") {
		for ((auth, requests) in listOf(false to urls, true to urls + loginUrls)) serve(auth) { server ->
			for ((method, uri) in requests) withClue("auth.enabled $auth, ${method.value} $uri") {
				shouldLogOnly(MALFORMED_URL) { shouldBeRefused(server.answer(method, uri), MALFORMED_URL) }
			}
		}
	}

	test("Netty, which decodes the query itself, gives the same answers and log lines") {
		val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
			installServer(auth = true, identityProvider("access_token=t&token_type=Bearer"))
		}.start(wait = false)
		try {
			val port = server.engine.resolvedConnectors().first().port
			for ((method, uri) in urls + loginUrls) withClue("${method.value} $uri") {
				shouldLogOnly(MALFORMED_URL) { shouldBeRefused(send(port, method, uri), MALFORMED_URL) }
			}
			shouldLogOnly(malformedCookie) {
				val cookie = HttpHeaders.Cookie to "$REFRESH_TOKEN_COOKIE=$secret%zz"
				shouldBeRefused(send(port, HttpMethod.Post, "/auth/refresh", cookie), malformedCookie)
			}
		} finally {
			server.stop(gracePeriodMillis = 100, timeoutMillis = 1000)
		}
	}

	test("a refresh cookie with a malformed % is answered 400 and counted by the rate limit") {
		serve(auth = true) { server ->
			val cookie = HttpHeaders.Cookie to "$REFRESH_TOKEN_COOKIE=$secret%zz"

			for (left in listOf("19", "18")) shouldLogOnly(malformedCookie) {
				val call = server.answer(HttpMethod.Post, "/auth/refresh", cookie)
				shouldBeRefused(call, malformedCookie)
				call.response.headers["X-RateLimit-Remaining"] shouldBe left
			}
		}
	}

	test("a login whose cookie has a malformed % is refused, and its authorization code is not exchanged") {
		val provider = identityProvider("access_token=t&token_type=Bearer")
		serve(auth = true, provider) { server ->
			val state = beginLogin()
			val cookie = HttpHeaders.Cookie to "${loginFlowCookieName(state, secure = false)}=$secret%zz"

			val uri = "/auth/callback/idp?code=c&state=${state.encodeURLParameter()}"
			val call = server.answer(HttpMethod.Get, uri, cookie)

			call.response.status() shouldBe HttpStatusCode.Unauthorized
			call.response.byteContent?.decodeToString().orEmpty() shouldNotContain secret
			provider.requestHistory.map { it.url.encodedPath } shouldBe listOf("/.well-known/openid-configuration")
		}
	}

	test("a cancelled login whose cookie has a malformed % is answered 400") {
		serve(auth = true) { server ->
			val state = beginLogin()
			val cookie = HttpHeaders.Cookie to "${loginFlowCookieName(state, secure = false)}=$secret%zz"

			shouldLogOnly(malformedCookie) {
				val uri = "/auth/callback/idp?error=access_denied&state=${state.encodeURLParameter()}"
				shouldBeRefused(server.answer(HttpMethod.Get, uri, cookie), malformedCookie)
			}
		}
	}

	test("a malformed % in the identity provider's answer is no mistake of the request, and fails the login") {
		val provider = identityProvider("access_token=%zz&token_type=Bearer")
		serve(auth = true, provider) { server ->
			val state = beginLogin()
			val cookie = HttpHeaders.Cookie to "${loginFlowCookieName(state, secure = false)}=1"

			val uri = "/auth/callback/idp?code=c&state=${state.encodeURLParameter()}"
			server.answer(HttpMethod.Get, uri, cookie).response.status() shouldBe HttpStatusCode.Unauthorized
			provider.requestHistory.last().url.encodedPath shouldBe "/token"
		}
	}

	test("the web app of another origin may read the answer about a malformed %") {
		serve(auth = true) { server ->
			val call = server.answer(HttpMethod.Get, "/api/v1/config/resolved?profile=%zz", HttpHeaders.Origin to app)

			shouldBeRefused(call, MALFORMED_URL)
			call.response.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe app
		}
	}

	test("a malformed % in the query of a plain HTTP request is answered 400 where others are sent to HTTPS") {
		testApplication {
			lateinit var server: Application
			application {
				configureSerialization()
				configureStatusPages()
				configureHttpsRedirect(ServerConfig(tls = TlsConfig(keystorePath = "/tmp/ks.p12")))
				routing { get("/test") { call.respondText("ok") } }
				server = this
			}
			startApplication()

			shouldBeRefused(server.answer(HttpMethod.Get, "/test?token=$secret%zz"), MALFORMED_URL)
		}
	}

	test("a request refused as too large before it is routed is told so, though its query has a malformed % too") {
		testApplication {
			lateinit var server: Application
			application {
				configureSerialization()
				configureStatusPages()
				intercept(ApplicationCallPipeline.Plugins) { throw PayloadTooLargeException(16) }
				server = this
			}
			startApplication()

			val call = server.answer(HttpMethod.Get, "/test?token=$secret%zz")

			call.response.status() shouldBe HttpStatusCode.PayloadTooLarge
			val body = call.response.byteContent.shouldNotBeNull().decodeToString()
			body shouldNotContain secret
			Json.decodeFromString<ApiError>(body) shouldBe
				ApiError(error = "PAYLOAD_TOO_LARGE", message = PayloadTooLargeException(16).message.shouldNotBeNull())
		}
	}
})
