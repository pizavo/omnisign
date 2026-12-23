package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.auth.ExposedHandoffCodeStore
import cz.pizavo.omnisign.auth.ExposedPkceVerifierStore
import cz.pizavo.omnisign.auth.ExposedRefreshTokenStore
import cz.pizavo.omnisign.auth.OidcDiscoveryService
import cz.pizavo.omnisign.auth.PkceService
import cz.pizavo.omnisign.auth.SESSIONS_DB_FILE_PROPERTY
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
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.jdbc.Database
import java.io.File
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * Tests of [NoStore] on the `/auth` routes: every answer that carries a token or a hand-off code
 * says `Cache-Control: no-store`, once, and so do the errors of those routes.
 *
 * The identity provider is GitHub, played by a [MockEngine].
 */
class NoStoreTest : FunSpec({

	val app = "https://app.example.com/"
	val wide = RateLimitConfig.Zone(limit = 1_000, refillPeriodSeconds = 3_600)

	val alice = AuthenticatedPrincipal(
		userId = "alice-id",
		email = "alice@example.com",
		displayName = "Alice",
		providerName = "github",
		authTime = Clock.System.now(),
	)

	/** GitHub's token endpoint and user API. */
	val github = MockEngine { request ->
		val url = request.url.toString()
		when {
			url.startsWith(OidcDiscoveryService.GITHUB_TOKEN_URL) -> respond(
				"access_token=gh-access-token&token_type=bearer",
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString()),
			)
			url.startsWith(OidcDiscoveryService.GITHUB_USER_API_URL) -> respond(
				"""{"id":12345,"login":"octocat","email":"octocat@example.com","name":"The Octocat"}""",
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
			)
			else -> respond("unexpected IdP request: $url", HttpStatusCode.InternalServerError)
		}
	}

	/** Run [block] against a server with sign-in [enabled], handing it the sessions database. */
	fun withServer(
		enabled: Boolean = true,
		rateLimiting: RateLimitConfig? = RateLimitConfig(auth = wide, api = wide),
		block: suspend ApplicationTestBuilder.(Database) -> Unit,
	) {
		val dbFile = File.createTempFile("no-store-test-", ".db").also { it.delete() }
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
		try {
			testApplication {
				application {
					module(
						ServerConfig(
							listen = ListenConfig(host = "127.0.0.1"),
							auth = AuthConfig(
								enabled = enabled,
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
								allowedRedirectUris = listOf(app),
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
						github,
					)
				}
				block(Database.connect("jdbc:sqlite:${dbFile.absolutePath}", driver = "org.sqlite.JDBC"))
			}
		} finally {
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Go through a login whose start carries [query], and return the callback's answer. */
	suspend fun ApplicationTestBuilder.completeLogin(query: String = ""): HttpResponse {
		val browser = createClient {
			followRedirects = false
			install(HttpCookies)
		}
		val redirect = browser.get("/auth/redirect/github$query")
		val state = Url(redirect.headers[HttpHeaders.Location].shouldNotBeNull()).parameters["state"].shouldNotBeNull()
		return browser.get("/auth/callback/github") {
			url {
				parameters.append("code", "authorization-code-from-idp")
				parameters.append("state", state)
			}
		}
	}

	/** Post [json] to [path], or no body when it is `null`. */
	suspend fun ApplicationTestBuilder.post(path: String, json: String? = null): HttpResponse =
		client.post(path) {
			json?.let {
				contentType(ContentType.Application.Json)
				setBody(it)
			}
		}

	/** Check that [response] has [status] and may not be stored. */
	fun shouldNotBeStored(response: HttpResponse, status: HttpStatusCode) {
		response.status shouldBe status
		response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("no-store")
	}

	test("the callback's tokens, its redirect with a hand-off code and its refusals may not be stored") {
		withServer {
			val session = completeLogin()
			shouldNotBeStored(session, HttpStatusCode.OK)
			session.bodyAsText() shouldContain "refreshToken"

			val handoff = completeLogin("?returnTo=https%3A%2F%2Fapp.example.com%2F&handoffChallenge=challenge")
			shouldNotBeStored(handoff, HttpStatusCode.Found)
			handoff.headers[HttpHeaders.Location].shouldNotBeNull() shouldContain "code="

			shouldNotBeStored(client.get("/auth/callback/github?code=c&state=forged"), HttpStatusCode.Unauthorized)
		}
	}

	test("the answers of the exchange may not be stored") {
		withServer { database ->
			val verifier = "handoff-verifier-string-kept-by-the-client"
			val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
				MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
			)
			val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
			val codes = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }
			val code = codes.issue(alice, challenge, 30.seconds)
			val exchange = """{"code":"$code","codeVerifier":"$verifier"}"""

			shouldNotBeStored(post("/auth/exchange", exchange), HttpStatusCode.OK)
			shouldNotBeStored(post("/auth/exchange", exchange), HttpStatusCode.Unauthorized)
			shouldNotBeStored(post("/auth/exchange"), HttpStatusCode.BadRequest)
		}
	}

	test("the answers of a refresh may not be stored") {
		withServer { database ->
			val token = ExposedRefreshTokenStore(database).also { it.initSchema() }.issue(alice, 1.days).token
			val refresh = """{"refreshToken":"$token"}"""

			shouldNotBeStored(post("/auth/refresh", refresh), HttpStatusCode.OK)
			shouldNotBeStored(post("/auth/refresh", refresh), HttpStatusCode.Unauthorized)
			shouldNotBeStored(post("/auth/refresh"), HttpStatusCode.BadRequest)
		}
	}

	test("the answer of a sign-out may not be stored, with and without a rate limit") {
		listOf(RateLimitConfig(auth = wide, api = wide), null).forEach { rateLimiting ->
			withServer(rateLimiting = rateLimiting) {
				shouldNotBeStored(post("/auth/logout"), HttpStatusCode.NoContent)
			}
		}
	}

	test("an answer the rate limit gives in place of the route may not be stored") {
		val single = RateLimitConfig.Zone(limit = 1, refillPeriodSeconds = 3_600)
		withServer(rateLimiting = RateLimitConfig(auth = single, api = wide)) {
			shouldNotBeStored(post("/auth/refresh"), HttpStatusCode.BadRequest)
			shouldNotBeStored(post("/auth/refresh"), HttpStatusCode.TooManyRequests)
		}
	}

	test("an answer of a server without sign-in may not be stored") {
		withServer(enabled = false) {
			shouldNotBeStored(post("/auth/refresh"), HttpStatusCode.ServiceUnavailable)
			shouldNotBeStored(post("/auth/exchange"), HttpStatusCode.ServiceUnavailable)
		}
	}

	test("the header stays with the sign-in routes") {
		withServer {
			client.get("/api/v1/health").headers[HttpHeaders.CacheControl].shouldBeNull()
		}
	}
})
