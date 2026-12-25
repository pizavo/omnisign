package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.auth.ExposedLoginRequestStore
import cz.pizavo.omnisign.auth.ExposedPkceVerifierStore
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
import cz.pizavo.omnisign.auth.connectSessionsDb
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.RateLimitConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Tests of [loginReturnFilter]: a login that asks to be returned to an address outside
 * `auth.allowedRedirectUris` is refused at `/auth/redirect`, before anything of it is stored or the
 * browser is sent to the identity provider.
 *
 * The provider is GitHub, whose endpoints need no discovery, so no request leaves the server.
 */
class LoginReturnFilterTest : FunSpec({

	val app = "https://app.example.com/"
	val unlimited = RateLimitConfig.Zone(limit = 1_000, refillPeriodSeconds = 3_600)

	/** Run [block] against a server whose logins may return to [allowed], handing it the sessions database. */
	fun withServer(
		allowed: List<String> = listOf(app),
		rateLimiting: RateLimitConfig? = RateLimitConfig(auth = unlimited, api = unlimited),
		block: suspend ApplicationTestBuilder.(Database) -> Unit,
	) {
		val dbFile = File.createTempFile("login-return-test-", ".db").also { it.delete() }
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
		try {
			testApplication {
				application {
					module(
						ServerConfig(
							listen = ListenConfig(host = "127.0.0.1"),
							auth = AuthConfig(
								enabled = true,
								providers = listOf(
									OidcProviderConfig(
										name = "github",
										preset = SsoProviderPreset.GITHUB,
										clientId = "test-client-id",
										allowedEmailDomains = listOf("*"),
									),
								),
								oauthStateSecret = "test-oauth-state-secret-padded-to-at-least-64-bytes-for-the-hmac!!"
									.sensitive(),
								allowedRedirectUris = allowed,
							),
							operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
							cors = CorsConfig(allowedOrigins = listOf("*")),
							rateLimiting = rateLimiting,
						),
						ServerSecrets(
							jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!"
								.sensitive(),
							tlsKeystorePassword = null,
							tlsPrivateKeyPassword = null,
							signingKeystorePassword = null,
							oidcClientSecrets = mapOf("github" to "test-client-secret".sensitive()),
						),
						MockEngine { respond("no request is expected", HttpStatusCode.InternalServerError) },
					)
				}
				block(connectSessionsDb(dbFile))
			}
		} finally {
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Start a login at [path] that asks to be returned to [returnTo], with [challenge] for the hand-off, if given. */
	suspend fun ApplicationTestBuilder.startLogin(
		returnTo: String?,
		challenge: String? = "challenge",
		path: String = "/auth/redirect/github",
	): HttpResponse =
		createClient { followRedirects = false }.get(path) {
			url {
				returnTo?.let { parameters.append(RETURN_TO_PARAMETER, it) }
				challenge?.let { parameters.append(HANDOFF_CHALLENGE_PARAMETER, it) }
			}
		}

	/** How many rows [table] holds. */
	fun Database.rowCount(table: String): Int = transaction(this) {
		exec("SELECT COUNT(*) FROM $table") { rows ->
			rows.next()
			rows.getInt(1)
		}.shouldNotBeNull()
	}

	/** Check that [response] refuses the address and starts nothing. */
	suspend fun shouldBeRefused(response: HttpResponse) {
		response.status shouldBe HttpStatusCode.BadRequest
		Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldBe
			"REDIRECT_URI_NOT_ALLOWED"
		response.headers[HttpHeaders.Location].shouldBeNull()
		response.headers.getAll(HttpHeaders.SetCookie).orEmpty().shouldBeEmpty()
	}

	test("a login to an address the list lacks is refused before it starts") {
		withServer { database ->
			ExposedLoginRequestStore(database).initSchema()
			ExposedPkceVerifierStore(database).initSchema()
			listOf(
				"https://attacker.example/",
				"https://app.example.com",
				"https://app.example.com/other",
				"https://app.example.com.attacker.example/",
				"https://app.example.com/" + "a".repeat(3_000),
			).forEach { returnTo ->
				withClue(returnTo.take(60)) {
					shouldBeRefused(startLogin(returnTo))
				}
			}

			database.rowCount("login_requests") shouldBe 0
			database.rowCount("pkce_verifiers") shouldBe 0
		}
	}

	test("the callback starts no login, to such an address or to one the list has") {
		withServer { database ->
			ExposedLoginRequestStore(database).initSchema()
			ExposedPkceVerifierStore(database).initSchema()

			listOf("https://attacker.example/", app).forEach { returnTo ->
				withClue(returnTo) {
					val response = startLogin(returnTo, path = "/auth/callback/github")

					response.status shouldBe HttpStatusCode.Unauthorized
					response.headers[HttpHeaders.Location].shouldBeNull()
					response.headers.getAll(HttpHeaders.SetCookie).orEmpty().shouldBeEmpty()
				}
			}

			database.rowCount("login_requests") shouldBe 0
			database.rowCount("pkce_verifiers") shouldBe 0
		}
	}

	test("it is refused without a challenge, too") {
		withServer { shouldBeRefused(startLogin("https://attacker.example/", challenge = null)) }
	}

	test("a server that lists no address refuses every one") {
		withServer(allowed = emptyList()) { shouldBeRefused(startLogin(app)) }
	}

	test("a login to a listed address starts, and so does one that names none") {
		withServer { database ->
			listOf(app, null, " ").forEach { returnTo ->
				withClue("returnTo=$returnTo") {
					val response = startLogin(returnTo)
					response.status shouldBe HttpStatusCode.Found
					response.headers[HttpHeaders.Location].shouldNotBeNull() shouldStartWith
						"https://github.com/login/oauth/authorize"
				}
			}

			database.rowCount("login_requests") shouldBe 1
			database.rowCount("pkce_verifiers") shouldBe 3
		}
	}

	test("a sign-out is not refused for such an address, whether requests are limited or not") {
		listOf(RateLimitConfig(auth = unlimited, api = unlimited), null).forEach { rateLimiting ->
			withClue("rateLimiting=$rateLimiting") {
				withServer(rateLimiting = rateLimiting) {
					client.post("/auth/logout?$RETURN_TO_PARAMETER=https://attacker.example/").status shouldBe
						HttpStatusCode.NoContent
				}
			}
		}
	}

	test("refused logins count against the auth rate limit") {
		val auth = RateLimitConfig.Zone(limit = 1, refillPeriodSeconds = 3_600)
		withServer(rateLimiting = RateLimitConfig(auth = auth, api = unlimited)) {
			shouldBeRefused(startLogin("https://attacker.example/"))
			startLogin("https://attacker.example/").status shouldBe HttpStatusCode.TooManyRequests
			startLogin(app).status shouldBe HttpStatusCode.TooManyRequests
		}
	}

	test("the refused address is logged on one line, and only its beginning") {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		withServer {
			logger.addAppender(appender)
			try {
				startLogin("https://attacker.example/\n2026-01-01 forged\u2028line\u202E" + "a".repeat(1_000))
			} finally {
				logger.detachAppender(appender)
			}
		}

		val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
		warning shouldContain "'https://attacker.example/?2026-01-01 forged?line?a"
		warning shouldContain "auth.allowedRedirectUris"
		warning shouldNotContain "\n"
		warning shouldNotContain "a".repeat(200)
	}
})
