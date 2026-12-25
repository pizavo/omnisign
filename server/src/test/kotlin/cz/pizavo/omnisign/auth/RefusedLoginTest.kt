package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.formUrlEncode
import io.ktor.http.headersOf
import io.ktor.http.setCookie
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.sql.DriverManager
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies where the browser of a refused login ends: back at the app that started the login, with the refusal's code
 * and nothing else, when `auth.allowedRedirectUris` lists the app and this browser started the login; and at the
 * server's own answer, sent nowhere, in every other case.
 *
 * The identity provider is a mock engine, and the logins are kept in a temporary database.
 */
class RefusedLoginTest : FunSpec({

	val app = "https://app.example.com/"
	val idp = "https://idp.example"
	val stateSecret = "oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive()
	val secrets = ServerSecrets(
		jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = mapOf("idp" to "client-secret".sensitive()),
	)
	val octocat = """{"sub":"u1","email":"octocat@example.com","email_verified":true}"""
	val failedSignIn = "The sign-in through provider 'idp' failed. Start a new one, and if that fails too, tell the " +
		"operator of this server."
	lateinit var sessionsDb: File

	beforeTest {
		sessionsDb = File.createTempFile("refused-login-", ".db").also { it.delete() }
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, sessionsDb.absolutePath)
	}

	afterTest {
		System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
		sessionsDb.delete()
		File("${sessionsDb.absolutePath}-journal").delete()
	}

	/** The provider the logins go through. */
	fun provider(
		preset: SsoProviderPreset? = null,
		verifyIdToken: Boolean = false,
		allowedEmailDomains: List<String> = listOf("*"),
		requiredClaims: Map<String, List<String>> = emptyMap(),
		pkce: Boolean = true,
	) = OidcProviderConfig(
		name = "idp",
		preset = preset,
		clientId = "client-id",
		scopes = listOf("openid", "email"),
		discoveryUrl = if (preset == null) "$idp/.well-known/openid-configuration" else null,
		allowedEmailDomains = allowedEmailDomains,
		requiredClaims = requiredClaims,
		verifyIdToken = verifyIdToken,
		pkce = pkce,
	)

	/**
	 * A login the server refuses with [refusal], and with [status] when it answers the browser itself.
	 *
	 * @property token The identity provider's answer to the code, or `null` when it does not redeem it.
	 * @property tokenStatus The status it sends [token] with.
	 * @property tokenType The content type it sends [token] with.
	 * @property tokenFailure What the request for the token fails with, or `null` when it is answered.
	 * @property stoppedAtProxy Whether the code does not get past the server's outbound proxy.
	 * @property userInfo Its answer about the user, or `null` when it fails.
	 * @property userInfoStatus The status it sends [userInfo] with.
	 * @property verified What the id_token says, or `null` for the server's own verifier, which refuses the one in
	 *   [token].
	 */
	class Refused(
		val refusal: LoginRefusal,
		val status: HttpStatusCode,
		val provider: OidcProviderConfig,
		val token: String? = """{"access_token":"t","token_type":"Bearer","id_token":"not-a-jwt"}""",
		val tokenStatus: HttpStatusCode = HttpStatusCode.OK,
		val tokenType: ContentType = ContentType.Application.Json,
		val tokenFailure: Exception? = null,
		val stoppedAtProxy: Boolean = false,
		val userInfo: String? = octocat,
		val userInfoStatus: HttpStatusCode = HttpStatusCode.OK,
		val verified: VerifiedIdToken? = null,
	)

	val refusedLogins = listOf(
		Refused(LoginRefusal.OAUTH_FAILED, HttpStatusCode.Unauthorized, provider(), token = null),
		Refused(LoginRefusal.PROXY_FAILED, HttpStatusCode.Unauthorized, provider(), stoppedAtProxy = true),
		Refused(
			LoginRefusal.ID_TOKEN_MISSING,
			HttpStatusCode.Unauthorized,
			provider(verifyIdToken = true),
			token = """{"access_token":"t","token_type":"Bearer"}""",
		),
		Refused(LoginRefusal.ID_TOKEN_INVALID, HttpStatusCode.Unauthorized, provider(verifyIdToken = true)),
		Refused(
			LoginRefusal.ID_TOKEN_SUB_MISMATCH,
			HttpStatusCode.Unauthorized,
			provider(verifyIdToken = true),
			verified = VerifiedIdToken(subject = "someone-else", email = null, issuer = idp),
		),
		Refused(LoginRefusal.USERINFO_FAILED, HttpStatusCode.Unauthorized, provider(), userInfo = null),
		Refused(
			LoginRefusal.DOMAIN_NOT_ALLOWED,
			HttpStatusCode.Forbidden,
			provider(allowedEmailDomains = listOf("other.example")),
		),
		Refused(
			LoginRefusal.EMAIL_NOT_VERIFIED,
			HttpStatusCode.Forbidden,
			provider(allowedEmailDomains = listOf("example.com")),
			userInfo = """{"sub":"u1","email":"octocat@example.com","email_verified":false}""",
		),
		Refused(
			LoginRefusal.CLAIMS_NOT_SATISFIED,
			HttpStatusCode.Forbidden,
			provider(requiredClaims = mapOf("role" to listOf("signer"))),
		),
	)

	/** Answers as the identity provider of [login], whose discovery document is served at [discoveryUrl]. */
	fun identityProvider(login: Refused, discoveryUrl: String) = MockEngine { request ->
		val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
		if (login.stoppedAtProxy && request.url.toString() == "$idp/token") throw OutboundProxyException("It is down")
		when (request.url.toString()) {
			discoveryUrl -> respond(
				"""
				{"issuer":"$idp","authorization_endpoint":"$idp/authorize","token_endpoint":"$idp/token",
				 "userinfo_endpoint":"$idp/userinfo","jwks_uri":"$idp/jwks"}
				""".trimIndent(),
				headers = json,
			)

			"$idp/token" -> login.tokenFailure?.let { throw it }
				?: login.token?.let {
					respond(it, login.tokenStatus, headersOf(HttpHeaders.ContentType, login.tokenType.toString()))
				}
				?: respond("""{"error":"invalid_client"}""", HttpStatusCode.BadRequest, json)

			"$idp/userinfo" -> login.userInfo?.let { respond(it, login.userInfoStatus, json) }
				?: respond("no such user", HttpStatusCode.InternalServerError)

			else -> respond("unexpected request: ${request.url}", HttpStatusCode.InternalServerError)
		}
	}

	/**
	 * Run a server that signs users in through [login]'s provider and returns them to [app] alone, with [overrides] in
	 * place of the definitions of its own graph.
	 */
	fun serve(
		login: Refused,
		overrides: Module = module { },
		block: suspend ApplicationTestBuilder.() -> Unit,
	) = testApplication {
		val discoveryUrl = (login.provider.discoveryUrl ?: login.provider.preset?.discoveryUrl).shouldNotBeNull()
		application {
			module(
				ServerConfig(
					listen = ListenConfig(host = "127.0.0.1"),
					auth = AuthConfig(
						enabled = true,
						providers = listOf(login.provider),
						oauthStateSecret = stateSecret,
						allowedRedirectUris = listOf(app),
					),
					operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
					cors = CorsConfig(allowedOrigins = listOf("https://app.example.com")),
				),
				secrets,
				identityProvider(login, discoveryUrl),
			)
			login.verified?.let { verified ->
				val verifier = mockk<IdTokenVerifier> { coEvery { verify(any(), any()) } returns verified }
				getKoin().loadModules(listOf(module { single<IdTokenVerifier> { verifier } }))
			}
			getKoin().loadModules(listOf(overrides))
		}
		block()
	}

	/** A client that follows no redirects and keeps the cookies the server sets, as a browser does. */
	fun ApplicationTestBuilder.browser() = createClient {
		followRedirects = false
		install(HttpCookies)
	}

	/** Have the database hold the request to return the login with [state] to [returnTo]. */
	suspend fun park(state: String, returnTo: String) {
		val database = connectSessionsDb(sessionsDb)
		val logins = ExposedLoginRequestStore(database).apply { initSchema() }
		logins.put(state, LoginRequest(returnTo, "challenge-value"), LOGIN_FLOW_TTL)
	}

	/**
	 * Start a login from [browser], to be returned to [returnTo] unless it is `null`, and return its `state`.
	 *
	 * The server starts no login that is to return to a page its list lacks, so the request to return to one is put
	 * into the database, where it stands when the page was taken off the list while the user signed in.
	 */
	suspend fun start(browser: HttpClient, returnTo: String?): String {
		val redirect = browser.get("/auth/redirect/idp") {
			if (returnTo == app) {
				url.parameters.append("returnTo", returnTo)
				url.parameters.append("handoffChallenge", "challenge-value")
			}
		}
		val state = Url(redirect.headers[HttpHeaders.Location].shouldNotBeNull()).parameters["state"].shouldNotBeNull()
		if (returnTo != null && returnTo != app) park(state, returnTo)
		return state
	}

	/** Return to the callback from [browser] with [state] and [answer], what the identity provider adds to it. */
	suspend fun callBack(
		browser: HttpClient,
		state: String,
		vararg answer: Pair<String, String> = arrayOf("code" to "authorization-code"),
		cookie: String? = null,
	): HttpResponse = browser.get("/auth/callback/idp") {
		answer.forEach { (name, value) -> url.parameters.append(name, value) }
		url.parameters.append("state", state)
		cookie?.let { header(HttpHeaders.Cookie, "$it=1") }
	}

	/** The `state` of each login the database still holds a request to return for. */
	fun parkedLogins(): List<String> =
		DriverManager.getConnection("jdbc:sqlite:${sessionsDb.absolutePath}").use { connection ->
			connection.createStatement().use { statement ->
				statement.executeQuery("SELECT state FROM login_requests").use { rows ->
					generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
				}
			}
		}

	/** Check that the server answered [response] itself as it refuses [login], and sent the browser nowhere. */
	suspend fun shouldBeTheServersOwnAnswer(response: HttpResponse, login: Refused) {
		response.status shouldBe login.status
		response.headers[HttpHeaders.Location].shouldBeNull()
		Json.decodeFromString<ApiError>(response.bodyAsText()).error shouldBe login.refusal.name
	}

	/**
	 * Check that the server answered [response] itself, sent the browser nowhere, and says that the login is not one
	 * under way in this browser.
	 */
	suspend fun shouldSayTheLoginIsOver(response: HttpResponse) {
		response.status shouldBe HttpStatusCode.Unauthorized
		response.headers[HttpHeaders.Location].shouldBeNull()
		Json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe ApiError(
			error = "OAUTH_FAILED",
			message = "This sign-in is over, or it was started in another browser or with cookies blocked. " +
				"Start a new one.",
		)
	}

	/** Sign in through [login]'s provider from an app and without a hand-off, and return what the server logs. */
	fun logOf(
		login: Refused,
		overrides: Module = module { },
		check: suspend (returned: HttpResponse, answered: HttpResponse) -> Unit = { _, _ -> },
	): List<ILoggingEvent> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val server = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
		server.addAppender(appender)
		try {
			serve(login, overrides) {
				val browser = browser()
				check(
					callBack(browser, start(browser, returnTo = app)),
					callBack(browser, start(browser, returnTo = null)),
				)
			}
		} finally {
			server.detachAppender(appender)
		}
		return appender.list
	}

	test("the logins below cover every refusal, but for the one of a cancelled login") {
		refusedLogins.map { it.refusal } + LoginRefusal.ACCESS_DENIED shouldContainExactlyInAnyOrder
			LoginRefusal.entries
	}

	test("returns the browser to the app that started the login, with the refusal's code and nothing else") {
		refusedLogins.forEach { login ->
			withClue(login.refusal) {
				serve(login) {
					val browser = browser()

					val callback = callBack(browser, start(browser, returnTo = app))

					callback.status shouldBe HttpStatusCode.Found
					callback.headers[HttpHeaders.Location] shouldBe "$app?error=${login.refusal.name}"
					callback.bodyAsText() shouldBe ""
					parkedLogins() shouldBe emptyList()
				}
			}
		}
	}

	test("answers a login that began without a hand-off itself") {
		refusedLogins.forEach { login ->
			withClue(login.refusal) {
				serve(login) {
					val browser = browser()

					shouldBeTheServersOwnAnswer(callBack(browser, start(browser, returnTo = null)), login)
				}
			}
		}
	}

	test("signs nobody in on an error answer of the identity provider, or on one that names no user") {
		val failure = HttpStatusCode.ServiceUnavailable
		val answers = mapOf(
			"a token with an error status" to
				Refused(LoginRefusal.OAUTH_FAILED, HttpStatusCode.Unauthorized, provider(), tokenStatus = failure),
			"a user with an error status" to
				Refused(
					LoginRefusal.USERINFO_FAILED,
					HttpStatusCode.Unauthorized,
					provider(),
					userInfoStatus = failure,
				),
			"an id and a login without a sub" to Refused(
				LoginRefusal.USERINFO_FAILED,
				HttpStatusCode.Unauthorized,
				provider(),
				userInfo = """{"id":"request-4711","login":"gateway","email":"octocat@example.com"}""",
			),
			"an empty sub" to Refused(
				LoginRefusal.USERINFO_FAILED,
				HttpStatusCode.Unauthorized,
				provider(),
				userInfo = """{"sub":"","id":"request-4711","email":"octocat@example.com"}""",
			),
		)
		answers.forEach { (answer, login) ->
			withClue(answer) {
				serve(login) {
					val browser = browser()

					callBack(browser, start(browser, returnTo = app)).headers[HttpHeaders.Location] shouldBe
						"$app?error=${login.refusal.name}"
					shouldBeTheServersOwnAnswer(callBack(browser, start(browser, returnTo = null)), login)
				}
			}
		}
	}

	test("refuses a user whose ID or address the sessions database would not hold, and a token that is no token") {
		val answers = mapOf(
			"an ID of 257 characters" to Refused(
				LoginRefusal.USERINFO_FAILED,
				HttpStatusCode.Unauthorized,
				provider(),
				userInfo = """{"sub":"${"u".repeat(257)}"}""",
			),
			"an address of 321 characters" to Refused(
				LoginRefusal.USERINFO_FAILED,
				HttpStatusCode.Unauthorized,
				provider(),
				userInfo = """{"sub":"u1","email":"${"e".repeat(309)}@example.com"}""",
			),
			"an address of 321 characters in the id_token" to Refused(
				LoginRefusal.USERINFO_FAILED,
				HttpStatusCode.Unauthorized,
				provider(verifyIdToken = true),
				verified = VerifiedIdToken(subject = "u1", email = "e".repeat(309) + "@example.com", issuer = idp),
			),
			"an id_token whose header is JSON null" to Refused(
				LoginRefusal.ID_TOKEN_INVALID,
				HttpStatusCode.Unauthorized,
				provider(verifyIdToken = true),
				token = """{"access_token":"t","token_type":"Bearer","id_token":"bnVsbA.e30.c2ln"}""",
			),
		)
		answers.forEach { (answer, login) ->
			withClue(answer) {
				serve(login) {
					val browser = browser()

					callBack(browser, start(browser, returnTo = app)).headers[HttpHeaders.Location] shouldBe
						"$app?error=${login.refusal.name}"
					shouldBeTheServersOwnAnswer(callBack(browser, start(browser, returnTo = null)), login)
				}
			}
		}
	}

	test("signs in a user whose name is longer than the sessions database holds, with what it holds of the name") {
		val login = Refused(
			LoginRefusal.USERINFO_FAILED,
			HttpStatusCode.Unauthorized,
			provider(),
			userInfo = """{"sub":"u1","email":"octocat@example.com","name":"${"n".repeat(300)}"}""",
		)
		serve(login) {
			val browser = browser()

			val returned = callBack(browser, start(browser, returnTo = app))
			returned.headers[HttpHeaders.Location].shouldNotBeNull() shouldContain "$app?code="

			val answered = callBack(browser, start(browser, returnTo = null))
			answered.status shouldBe HttpStatusCode.OK
			Json.decodeFromString<TokenResponse>(answered.bodyAsText()).user.displayName shouldBe "n".repeat(256)
		}
	}

	test("returns the browser to the app on a failure nobody foresaw, wherever in the callback it happens") {
		val fault = IllegalStateException("the disk is full")
		val verifier = mockk<IdTokenVerifier> { coEvery { verify(any(), any()) } throws fault }
		val codes = mockk<HandoffCodeStore> { coEvery { issue(any(), any(), any()) } throws fault }
		val verifiers = mockk<PkceVerifierStore> {
			coEvery { put(any(), any(), any()) } returns Unit
			coEvery { consume(any()) } throws fault
		}
		val octocatSignsIn = Refused(LoginRefusal.OAUTH_FAILED, HttpStatusCode.OK, provider(verifyIdToken = true))
		val failures = mapOf(
			"verifying the id_token" to module { single<IdTokenVerifier> { verifier } },
			"storing the hand-off code" to module {
				single<IdTokenVerifier> {
					mockk { coEvery { verify(any(), any()) } returns VerifiedIdToken("u1", email = null, issuer = idp) }
				}
				single<HandoffCodeStore> { codes }
			},
			"looking up the PKCE verifier" to module { single<PkceVerifierStore> { verifiers } },
		)
		failures.forEach { (failure, overrides) ->
			withClue(failure) {
				val appender = ListAppender<ILoggingEvent>().apply { start() }
				val server = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
				server.addAppender(appender)
				try {
					serve(octocatSignsIn, overrides) {
						val browser = browser()

						val callback = callBack(browser, start(browser, returnTo = app))

						callback.status shouldBe HttpStatusCode.Found
						callback.headers[HttpHeaders.Location] shouldBe "$app?error=OAUTH_FAILED"
						callback.headers[HttpHeaders.CacheControl] shouldBe "no-store"
					}
				} finally {
					server.detachAppender(appender)
				}
				appender.list.mapNotNull { it.throwableProxy?.message } shouldBe listOf("the disk is full")
			}
		}
	}

	test("answers a failure nobody foresaw itself when the login began without a hand-off") {
		val verifier = mockk<IdTokenVerifier> {
			coEvery { verify(any(), any()) } throws IllegalStateException("the disk is full")
		}
		serve(
			Refused(LoginRefusal.OAUTH_FAILED, HttpStatusCode.InternalServerError, provider(verifyIdToken = true)),
			module { single<IdTokenVerifier> { verifier } },
		) {
			val browser = browser()

			val callback = callBack(browser, start(browser, returnTo = null))

			callback.status shouldBe HttpStatusCode.InternalServerError
			callback.headers[HttpHeaders.Location].shouldBeNull()
			Json.decodeFromString<ApiError>(callback.bodyAsText()).run {
				error shouldBe "INTERNAL_ERROR"
				details.shouldBeNull()
			}
		}
	}

	test("logs the status of an error answer about the user, and nothing of its body") {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val server = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
		server.addAppender(appender)
		try {
			val login = Refused(
				LoginRefusal.USERINFO_FAILED,
				HttpStatusCode.Unauthorized,
				provider(),
				userInfo = """{"id":"request-4711","message":"backend db-7 is down"}""",
				userInfoStatus = HttpStatusCode.ServiceUnavailable,
			)
			serve(login) {
				val browser = browser()
				callBack(browser, start(browser, returnTo = null))
			}
		} finally {
			server.detachAppender(appender)
		}

		val failure = appender.list.single { "Failed to resolve user info for provider 'idp'" in it.formattedMessage }
		failure.throwableProxy.message shouldBe "The user-info endpoint answered with HTTP 503"
		appender.list.forEach { event ->
			"${event.formattedMessage} ${event.throwableProxy?.message}" shouldNotContain "4711"
			"${event.formattedMessage} ${event.throwableProxy?.message}" shouldNotContain "db-7"
		}
	}

	test("never returns a browser to a page the server's list lacks, and uses its request up") {
		val lookalikes = listOf(
			"https://attacker.example/",
			"https://app.example.com",
			"https://app.example.com/?next=1",
			"https://app.example.com/@attacker.example/",
			"https://app.example.com.attacker.example/",
			"http://app.example.com/",
			"//app.example.com/",
			"/",
		)
		refusedLogins.forEach { login ->
			serve(login) {
				val browser = browser()
				lookalikes.forEach { returnTo ->
					withClue("${login.refusal} to $returnTo") {
						shouldBeTheServersOwnAnswer(callBack(browser, start(browser, returnTo)), login)
						parkedLogins() shouldBe emptyList()
					}
				}
			}
		}
	}

	test("returns a login the user cancelled, or the identity provider refused, without a word of the provider's") {
		val answers = mapOf(
			"access_denied" to LoginRefusal.ACCESS_DENIED,
			"user_cancelled_authorize" to LoginRefusal.ACCESS_DENIED,
			"server_error" to LoginRefusal.OAUTH_FAILED,
			"DOMAIN_NOT_ALLOWED&code=forged" to LoginRefusal.OAUTH_FAILED,
		)
		serve(refusedLogins.first()) {
			val browser = browser()
			answers.forEach { (error, refusal) ->
				withClue(error) {
					val answer = arrayOf("error" to error, "error_description" to "Call +1 555 0100 to unlock")

					val returned = callBack(browser, start(browser, returnTo = app), *answer)
					returned.status shouldBe HttpStatusCode.Found
					returned.headers[HttpHeaders.Location] shouldBe "$app?error=${refusal.name}"
					parkedLogins() shouldBe emptyList()

					listOf(null, "https://attacker.example/").forEach { returnTo ->
						val answered = callBack(browser, start(browser, returnTo), *answer)
						answered.status shouldBe HttpStatusCode.Unauthorized
						answered.headers[HttpHeaders.Location].shouldBeNull()
						Json.decodeFromString<ApiError>(answered.bodyAsText()) shouldBe ApiError(
							error = refusal.name,
							message = when (refusal) {
								LoginRefusal.ACCESS_DENIED ->
									"The sign-in was cancelled, or provider 'idp' refused it."

								else -> failedSignIn
							},
						)
						parkedLogins() shouldBe emptyList()
					}
				}
			}
		}
	}

	test("returns nobody without a state this server issued and the cookie of the browser it issued it to") {
		val answers = listOf("code" to "authorization-code", "error" to "access_denied")
		serve(refusedLogins.first { it.refusal == LoginRefusal.DOMAIN_NOT_ALLOWED }) {
			val owner = browser()
			val state = start(owner, returnTo = app)
			val other = browser().also { start(it, returnTo = null) }
			val expired = agedOAuthState(stateSecret, LOGIN_FLOW_TTL + 1.seconds)
			val forged = agedOAuthState("another-secret".repeat(5).sensitive(), 1.seconds)
			listOf(expired, forged).forEach { park(it, returnTo = app) }

			answers.forEach { answer ->
				val callbacks = mapOf(
					"no cookie" to callBack(browser(), state, answer),
					"another login's cookie" to callBack(other, state, answer),
					"an expired state" to
						callBack(browser(), expired, answer, cookie = loginFlowCookieName(expired, secure = false)),
					"a forged state" to
						callBack(browser(), forged, answer, cookie = loginFlowCookieName(forged, secure = false)),
					"a page named at the callback" to callBack(
						browser(),
						state,
						answer,
						"returnTo" to app,
						"handoffChallenge" to "challenge-value",
					),
				)
				callbacks.forEach { (case, response) ->
					withClue("$case, ${answer.first}") { shouldSayTheLoginIsOver(response) }
				}
			}

			parkedLogins() shouldContainExactlyInAnyOrder listOf(state, expired, forged)
			callBack(owner, state).headers[HttpHeaders.Location] shouldBe "$app?error=DOMAIN_NOT_ALLOWED"
		}
	}

	test("starts no login at the callback when it brings no state, or neither a code nor an error") {
		serve(refusedLogins.first { it.refusal == LoginRefusal.DOMAIN_NOT_ALLOWED }) {
			val browser = browser()
			val state = start(browser, returnTo = app)

			val callbacks = mapOf(
				"nothing" to browser.get("/auth/callback/idp"),
				"a code alone" to browser.get("/auth/callback/idp?code=authorization-code"),
				"an error alone" to browser.get("/auth/callback/idp?error=access_denied"),
				"a state alone" to browser.get("/auth/callback/idp?state=$state"),
				"a page to return to" to
					browser.get("/auth/callback/idp?returnTo=${app.encodeURLParameter()}&handoffChallenge=c"),
				"a form it lacks" to browser.get("/auth/callback/idp?code=authorization-code&state=$state") {
					header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
				},
			)

			callbacks.forEach { (case, response) ->
				withClue(case) {
					shouldSayTheLoginIsOver(response)
					response.setCookie() shouldBe emptyList()
				}
			}
			parkedLogins() shouldBe listOf(state)
			callBack(browser, state).headers[HttpHeaders.Location] shouldBe "$app?error=DOMAIN_NOT_ALLOWED"
		}
	}

	test("logs why it refused a state, and nothing the request said") {
		val expired = agedOAuthState(stateSecret, LOGIN_FLOW_TTL + 1.seconds)
		val forged = agedOAuthState("another-secret".repeat(5).sensitive(), 1.seconds)
		val notIssued = "its state is older than 5m or was not issued with this server's auth.oauthStateSecret"
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val omnisign = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
		serve(refusedLogins.first()) {
			listOf(
				"code=made-up&state=$expired" to notIssued,
				"error=access_denied&error_description=made-up&state=$forged" to notIssued,
				"code=made-up&state=made-up" to notIssued,
				"code=made-up&state=" to notIssued,
				"code=made-up" to "it brings no state",
			).forEach { (query, reason) ->
				withClue(query) {
					appender.list.clear()
					omnisign.addAppender(appender)
					val response = try {
						browser().get("/auth/callback/idp?$query")
					} finally {
						omnisign.detachAppender(appender)
					}

					shouldSayTheLoginIsOver(response)
					appender.list.single { "Refused a login callback" in it.formattedMessage }.run {
						level shouldBe Level.INFO
						formattedMessage shouldBe "Refused a login callback for provider 'idp': $reason"
					}
					appender.list.forEach { event ->
						listOf("made-up", expired, forged).forEach { event.formattedMessage shouldNotContain it }
					}
				}
			}
		}
	}

	test("returns the browser to the app when the login cannot be started, and leaves it no cookie") {
		val fault = IllegalStateException("the disk is full")
		val verifiers = mockk<PkceVerifierStore> { coEvery { put(any(), any(), any()) } throws fault }
		val requests = mockk<LoginRequestStore> { coEvery { put(any(), any(), any()) } throws fault }
		val failures = mapOf(
			"storing the PKCE verifier" to module { single<PkceVerifierStore> { verifiers } },
			"storing the login request" to module { single<LoginRequestStore> { requests } },
		)
		failures.forEach { (failure, overrides) ->
			withClue(failure) {
				val appender = ListAppender<ILoggingEvent>().apply { start() }
				val omnisign = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
				omnisign.addAppender(appender)
				try {
					serve(refusedLogins.first(), overrides) {
						val redirect = browser().get("/auth/redirect/idp") {
							url.parameters.append("returnTo", app)
							url.parameters.append("handoffChallenge", "challenge-value")
						}

						redirect.status shouldBe HttpStatusCode.Found
						redirect.headers[HttpHeaders.Location] shouldBe "$app?error=OAUTH_FAILED"
						redirect.headers[HttpHeaders.CacheControl] shouldBe "no-store"
						redirect.setCookie() shouldBe emptyList()
					}
				} finally {
					omnisign.detachAppender(appender)
				}
				appender.list.mapNotNull { it.throwableProxy?.message } shouldBe listOf("the disk is full")
			}
		}
	}

	test("answers a login itself that cannot be started and asks for no hand-off, or for one it cannot give") {
		val verifiers = mockk<PkceVerifierStore> {
			coEvery { put(any(), any(), any()) } throws IllegalStateException("the disk is full")
		}
		serve(refusedLogins.first(), module { single<PkceVerifierStore> { verifiers } }) {
			mapOf(
				"" to HttpStatusCode.InternalServerError,
				"?returnTo=${app.encodeURLParameter()}" to HttpStatusCode.InternalServerError,
				"?returnTo=https%3A%2F%2Fattacker.example%2F&handoffChallenge=c" to HttpStatusCode.BadRequest,
			).forEach { (query, status) ->
				withClue(query) {
					val redirect = browser().get("/auth/redirect/idp$query")

					redirect.status shouldBe status
					redirect.headers[HttpHeaders.Location].shouldBeNull()
					redirect.setCookie() shouldBe emptyList()
				}
			}
		}
	}

	test("says that the identity provider refused the code, and does not send the browser there for another") {
		val login = Refused(
			LoginRefusal.OAUTH_FAILED,
			HttpStatusCode.Unauthorized,
			provider(),
			token = """{"error":"invalid_grant","error_description":"Call +1 555 0100 to unlock"}""",
			tokenStatus = HttpStatusCode.BadRequest,
		)
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val plugins = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		plugins.addAppender(appender)
		try {
			serve(login) {
				val browser = browser()

				callBack(browser, start(browser, returnTo = app)).headers[HttpHeaders.Location] shouldBe
					"$app?error=OAUTH_FAILED"

				listOf(null, "https://attacker.example/").forEach { returnTo ->
					val state = start(browser, returnTo)
					val answered = callBack(browser, state)

					shouldBeTheServersOwnAnswer(answered, login)
					Json.decodeFromString<ApiError>(answered.bodyAsText()).message shouldBe
						"Provider 'idp' refused the authorization code of this sign-in, for instance because the " +
						"code had expired. Start a new sign-in."
					answered.setCookie().map { it.name to it.maxAge } shouldBe
						listOf(loginFlowCookieName(state, secure = false) to 0)
				}
			}
		} finally {
			plugins.detachAppender(appender)
		}

		val refusedCodes = appender.list.filter { "(invalid_grant)" in it.formattedMessage }
		refusedCodes.map { it.level } shouldBe List(3) { Level.WARN }
		appender.list.filter { "555 0100" in it.formattedMessage } shouldBe emptyList()
	}

	test("warns once of a code the identity provider does not redeem, with its error code and the settings to check") {
		val theClient = "Check the provider's clientId in the server's configuration and its client secret, " +
			"OMNISIGN_OIDC_IDP_CLIENT_SECRET."
		val theCode = "If this happens to every login, check that the redirect URI registered at the provider is the " +
			"one this server logged at startup, and that the clocks of both are right."
		val theRedirectUri = "Check that the redirect URI registered at the provider is the one this server logged " +
			"at startup, and that OMNISIGN_EXTERNAL_URL is the server's public address."
		val everything = "If this happens to every login, check the provider's clientId, its client secret and the " +
			"redirect URI registered there, and that this server reaches the provider's token endpoint."
		val badRequest = HttpStatusCode.BadRequest
		val answers = listOf(
			Triple(badRequest, """{"error":"redirect_uri_mismatch"}""", "(redirect_uri_mismatch)" to theRedirectUri),
			Triple(HttpStatusCode.Unauthorized, """{"error":"invalid_client"}""", "(invalid_client)" to theClient),
			Triple(badRequest, """{"error":"unauthorized_client"}""", "(unauthorized_client)" to theClient),
			Triple(
				HttpStatusCode.OK,
				"""{"error":"incorrect_client_credentials"}""",
				"(incorrect_client_credentials)" to theClient,
			),
			Triple(HttpStatusCode.OK, """{"error":"bad_verification_code"}""", "(bad_verification_code)" to theCode),
			Triple(badRequest, """{"error":"${"e".repeat(64)}"}""", "(${"e".repeat(64)})" to everything),
			Triple(
				badRequest,
				"""{"error":"invalid_client","error_description":"Call 5550100 (error code = forged)"}""",
				"(invalid_client)" to theClient,
			),
			Triple(
				badRequest,
				"""{"error":"${"5550100".repeat(10)}"}""",
				"with an error code of a form that is not logged" to everything,
			),
			Triple(
				badRequest,
				"""{"error":"invalid_client\nWARN 5550100"}""",
				"with an error code of a form that is not logged" to everything,
			),
			Triple(badRequest, """{"error":""}""", "with an error code of a form that is not logged" to everything),
		)
		answers.forEach { (status, body, expected) ->
			withClue("$status $body") {
				val (code, advice) = expected
				val login = Refused(
					LoginRefusal.OAUTH_FAILED,
					HttpStatusCode.Unauthorized,
					provider(),
					token = body,
					tokenStatus = status,
				)

				val logged = logOf(login) { returned, answered ->
					returned.headers[HttpHeaders.Location] shouldBe "$app?error=OAUTH_FAILED"
					answered.status shouldBe HttpStatusCode.Unauthorized
					Json.decodeFromString<ApiError>(answered.bodyAsText()) shouldBe
						ApiError("OAUTH_FAILED", failedSignIn)
				}

				val outcome = "refused the authorization code of a login $code"
				logged.filter { "authorization code of a login" in it.formattedMessage }
					.map { it.level to it.formattedMessage } shouldBe
					List(2) { Level.WARN to "Provider 'idp' $outcome, so nobody was signed in. $advice" }
				logged.filter { "before it was completed" in it.formattedMessage } shouldBe emptyList()
				logged.filter { "5550100" in it.formattedMessage } shouldBe emptyList()
			}
		}
	}

	test("says what went wrong when the identity provider gave no error code, and nothing of the failure's text") {
		fun failed(
			token: String? = null,
			tokenStatus: HttpStatusCode = HttpStatusCode.OK,
			tokenType: ContentType = ContentType.Application.Json,
			tokenFailure: Exception? = null,
			pkce: Boolean = true,
		) = Refused(
			LoginRefusal.OAUTH_FAILED,
			HttpStatusCode.Unauthorized,
			provider(pkce = pkce),
			token = token,
			tokenStatus = tokenStatus,
			tokenType = tokenType,
			tokenFailure = tokenFailure,
		)

		val failures = listOf(
			"HTTP 404" to failed("no page 5550100", HttpStatusCode.NotFound),
			"HTTP 503" to failed("call 5550100", HttpStatusCode(503, "call 5550100")),
			"HTTP 503" to failed("call 5550100", HttpStatusCode.ServiceUnavailable, pkce = false),
			"MissingAccessToken" to failed("""{"note":"5550100"}"""),
			"an answer that holds no token" to
				failed("<html>Sign in to call 5550100</html>", tokenType = ContentType("text", "html-5550100")),
			"UnknownHostException" to failed(tokenFailure = UnknownHostException("5550100.idp.example")),
			"SSLHandshakeException" to failed(tokenFailure = SSLHandshakeException("no path to 5550100")),
			"HttpRequestTimeoutException" to
				failed(tokenFailure = HttpRequestTimeoutException("https://idp.example/5550100", 10_000)),
			"IOException" to failed(
				tokenFailure = IOException("5550100: Access token query failed with http status 555 for the page"),
			),
			"IOException" to
				failed(tokenFailure = IOException("5550100: java.io.IOException: unsupported content type text/html")),
		)
		failures.forEach { (kind, login) ->
			withClue("$kind, PKCE ${login.provider.pkce}") {
				val logged = logOf(login) { returned, answered ->
					returned.headers[HttpHeaders.Location] shouldBe "$app?error=OAUTH_FAILED"
					Json.decodeFromString<ApiError>(answered.bodyAsText()) shouldBe
						ApiError("OAUTH_FAILED", failedSignIn)
				}

				val warning = "Provider 'idp' did not redeem the authorization code of a login and named no error " +
					"code ($kind), so nobody was signed in. If this happens to every login, check the provider's " +
					"clientId, its client secret and the redirect URI registered there, and that this server " +
					"reaches the provider's token endpoint."
				logged.filter { "authorization code of a login" in it.formattedMessage }
					.map { it.level to it.formattedMessage } shouldBe List(2) { Level.WARN to warning }
				logged.filter { "5550100" in it.formattedMessage } shouldBe emptyList()
			}
		}
	}

	test("does not blame the identity provider for a login whose code it was never sent") {
		val verifiers = mockk<PkceVerifierStore> {
			coEvery { put(any(), any(), any()) } returns Unit
			coEvery { consume(any()) } returns null
		}

		val logged = logOf(refusedLogins.first(), module { single<PkceVerifierStore> { verifiers } })

		logged.count { "has no PKCE verifier left" in it.formattedMessage } shouldBe 2
		logged.filter { "authorization code of a login" in it.formattedMessage } shouldBe emptyList()
	}

	test("says that a sign-in is over to a user who opens its callback from the browser's history") {
		serve(Refused(LoginRefusal.OAUTH_FAILED, HttpStatusCode.OK, provider())) {
			val browser = browser()
			val state = start(browser, returnTo = null)
			callBack(browser, state).status shouldBe HttpStatusCode.OK

			shouldSayTheLoginIsOver(callBack(browser, state))
			shouldSayTheLoginIsOver(callBack(browser, state, "error" to "access_denied"))
		}
	}

	test("returns the browser of a refused login once") {
		serve(refusedLogins.first { it.refusal == LoginRefusal.DOMAIN_NOT_ALLOWED }) {
			val browser = browser()
			val state = start(browser, returnTo = app)
			callBack(browser, state, "error" to "access_denied").status shouldBe HttpStatusCode.Found

			listOf("code" to "authorization-code", "error" to "access_denied").forEach { answer ->
				val cookie = loginFlowCookieName(state, secure = false)
				val replayed = callBack(createClient { followRedirects = false }, state, answer, cookie = cookie)
				withClue(answer.first) { replayed.headers[HttpHeaders.Location].shouldBeNull() }
			}
		}
	}

	test("completes no login with the state of a cancelled one") {
		listOf(app, null).forEach { returnTo ->
			serve(refusedLogins.first { it.refusal == LoginRefusal.DOMAIN_NOT_ALLOWED }) {
				val browser = browser()
				val state = start(browser, returnTo)
				val cookie = loginFlowCookieName(state, secure = false)

				val cancelled = callBack(browser, state, "error" to "access_denied")
				val again = callBack(browser, state)
				val withTheCookieKept = callBack(createClient { followRedirects = false }, state, cookie = cookie)

				withClue("returnTo $returnTo") {
					cancelled.setCookie().single { it.name == cookie }.maxAge shouldBe 0
					again.status shouldBe HttpStatusCode.Unauthorized
					withTheCookieKept.status shouldBe HttpStatusCode.Unauthorized
				}
			}
		}
	}

	test("returns a login cancelled at a provider that comes back with a form post") {
		val apple = provider(preset = SsoProviderPreset.APPLE, verifyIdToken = true)
		serve(Refused(LoginRefusal.ACCESS_DENIED, HttpStatusCode.Unauthorized, apple)) {
			val browser = browser()
			val state = start(browser, returnTo = app)

			val posted = browser.post("/auth/callback/idp") {
				header(HttpHeaders.Origin, "https://appleid.apple.com")
				contentType(ContentType.Application.FormUrlEncoded)
				setBody(listOf("state" to state, "error" to "user_cancelled_authorize").formUrlEncode())
			}
			posted.status shouldBe HttpStatusCode.SeeOther
			val callback = browser.get(Url(posted.headers[HttpHeaders.Location].shouldNotBeNull()).encodedPathAndQuery)

			callback.headers[HttpHeaders.Location] shouldBe "$app?error=ACCESS_DENIED"
		}
	}

	test("logs what the app is not told, for the operator") {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val routes = LoggerFactory.getLogger("cz.pizavo.omnisign.api.routes") as Logger
		routes.addAppender(appender)
		try {
			serve(refusedLogins.first { it.refusal == LoginRefusal.ID_TOKEN_MISSING }) {
				val browser = browser()
				callBack(browser, start(browser, returnTo = app)).status shouldBe HttpStatusCode.Found
			}
		} finally {
			routes.detachAppender(appender)
		}

		appender.list.map { it.formattedMessage }.single { "ID_TOKEN_MISSING" in it } shouldContain
			"set verifyIdToken: false in server.yml"
	}

	test("logs a cancelled login it returned to the app, and nothing of what the callback said") {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val plugins = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		plugins.addAppender(appender)
		try {
			serve(refusedLogins.first()) {
				val browser = browser()
				listOf(app, null).forEach { returnTo ->
					callBack(
						browser,
						start(browser, returnTo),
						"error" to "access_denied",
						"error_description" to "Call +1 555 0100 to unlock",
					)
				}
			}
		} finally {
			plugins.detachAppender(appender)
		}

		val logged = appender.list.map { it.formattedMessage }
		logged.filter { "before it was completed" in it } shouldBe
			listOf("A login through provider 'idp' failed with ACCESS_DENIED before it was completed")
		logged.filter { "555 0100" in it } shouldBe emptyList()
	}
})
