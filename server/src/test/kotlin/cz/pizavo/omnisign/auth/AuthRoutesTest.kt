package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.JwtAlgorithmType
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ProxyConfig
import cz.pizavo.omnisign.config.RateLimitConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.launchSessionStorePruneIfNeeded
import cz.pizavo.omnisign.module
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.sql.DriverManager
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Run [block] with [SESSIONS_DB_FILE_PROPERTY] pointing to a unique temp file, isolating the
 * refresh-token SQLite store from the user's real per-user data directory. Cleans up the
 * file (and SQLite journal sidecar) afterwards even on test failure.
 *
 * @param block Receives the temp DB file so the test can wire a side-channel
 *   [ExposedRefreshTokenStore] for seeding refresh tokens before the route exercises them.
 */
private inline fun <R> withTempSessionsDb(block: (File) -> R): R {
    val tempDb = File.createTempFile("sessions-test-", ".db").also { it.delete() }
    System.setProperty(SESSIONS_DB_FILE_PROPERTY, tempDb.absolutePath)
    try {
        return block(tempDb)
    } finally {
        System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
        tempDb.delete()
        File("${tempDb.absolutePath}-journal").delete()
    }
}

/**
 * Create an [ExposedRefreshTokenStore] pointing at [dbFile] for in-test seeding of
 * refresh tokens. Shares the SQLite file with the application's own store so writes
 * made here are visible to the running app.
 */
private fun testRefreshTokenStore(dbFile: File): ExposedRefreshTokenStore {
    val database = connectSessionsDb(dbFile)
    return ExposedRefreshTokenStore(database).also { it.initSchema() }
}

/**
 * Build a [ServerConfig] suitable for `/auth` integration tests: [auth] under test, on loopback,
 * with `VALIDATE` the only operation allowed. Allowing it would start the trusted-list warmup at
 * every `testApplication` boot; what skips the warmup is the `-Domnisign.backgroundServices=off`
 * that the `test` task passes, not this configuration. The auth tests do not exercise DSS, and the
 * test of a protected route asserts only on the auth gate (`shouldNotBe Unauthorized`).
 */
private fun authTestConfig(auth: AuthConfig?): ServerConfig =
    ServerConfig(
        listen = ListenConfig(host = "127.0.0.1"),
        auth = auth,
        operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
        cors = CorsConfig(allowedOrigins = listOf("*")),
    )

/**
 * A [MockEngine] standing in for the GitHub IdP: it answers the OAuth2 token exchange with a canned
 * bearer token (form-encoded, as GitHub does), the user API with [userInfoJson], and the account's
 * email list with [emailsJson]. Substituted for the CIO engine of the server's outbound
 * [io.ktor.client.HttpClient] via the [module] `httpClientEngine` seam, so the callback's
 * token-exchange -> UserInfo hop runs end-to-end with no live IdP. GitHub is deliberate: its
 * hard-coded endpoints skip OIDC discovery and its non-OIDC nature skips id_token verification, so
 * the mock only serves these three endpoints.
 *
 * @param userInfoJson The user API's answer.
 * @param tokenRequests Receives the form parameters of each token-exchange POST, so a spec can see
 *   what a real IdP would have been sent.
 * @param emailsJson The email list's answer.
 * @param emailsStatus The email list's status, e.g. `404` as GitHub answers without the
 *   `user:email` scope.
 * @param requestedUrls Receives the URL of every request the server makes.
 */
private fun githubIdpMockEngine(
    userInfoJson: String,
    tokenRequests: MutableList<Parameters> = mutableListOf(),
    emailsJson: String = "[]",
    emailsStatus: HttpStatusCode = HttpStatusCode.OK,
    requestedUrls: MutableList<String> = mutableListOf(),
): MockEngine =
    MockEngine { request ->
        val url = request.url.toString()
        requestedUrls += url
        when {
            url.startsWith(OidcDiscoveryService.GITHUB_TOKEN_URL) -> {
                tokenRequests += parseQueryString(request.body.toByteArray().decodeToString())
                respond(
                    "access_token=gh-access-token&token_type=bearer",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString()),
                )
            }
            url == OidcUserInfoService.GITHUB_USER_EMAILS_API_URL ->
                respond(
                    emailsJson,
                    emailsStatus,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            url.startsWith(OidcDiscoveryService.GITHUB_USER_API_URL) ->
                respond(
                    userInfoJson,
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            else -> respond("unexpected IdP request: $url", HttpStatusCode.InternalServerError)
        }
    }

/** UserInfo JSON for a GitHub user in the `example.com` email domain. */
private const val OCTOCAT_USER_INFO =
    """{"id":12345,"login":"octocat","email":"octocat@example.com","name":"The Octocat"}"""

/**
 * The GitHub email list of [OCTOCAT_USER_INFO]'s account, marking its public address [verified].
 *
 * @param verified The `verified` flag of `octocat@example.com`.
 */
private fun octocatEmails(verified: Boolean) =
    """[{"email":"octocat@example.com","verified":$verified,"primary":true,"visibility":"public"}]"""

/** Where [oidcIdpMockEngine]'s IdP publishes its discovery document. */
private const val TEST_IDP_DISCOVERY_URL = "https://idp.example/.well-known/openid-configuration"

/**
 * A [MockEngine] standing in for a standard OIDC IdP: it serves the discovery document at
 * [discoveryUrl], answers the token exchange with a canned bearer token and [idToken], and
 * UserInfo with [userInfoJson]. The IdP's signing keys are fetched outside the server's HTTP
 * client, so a spec that has the id_token verified serves them with [withJwksServer] and passes
 * that server's [jwksUri].
 *
 * @param userInfoJson UserInfo's answer.
 * @param idToken The id_token the token exchange returns, or `null` for none.
 * @param discoveryUrl Where the discovery document is served.
 * @param issuer The `issuer` the discovery document declares.
 * @param jwksUri The `jwks_uri` the discovery document declares.
 * @param declaresUserInfo Whether the discovery document names the UserInfo endpoint, as Sign in
 *   with Apple's does not.
 */
private fun oidcIdpMockEngine(
    userInfoJson: String,
    idToken: String? = null,
    discoveryUrl: String = TEST_IDP_DISCOVERY_URL,
    issuer: String = "https://idp.example",
    jwksUri: String = "https://idp.example/jwks",
    declaresUserInfo: Boolean = true,
): MockEngine =
    MockEngine { request ->
        val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val userInfoMember = if (declaresUserInfo) """"userinfo_endpoint":"https://idp.example/userinfo",""" else ""
        when (request.url.toString()) {
            discoveryUrl -> respond(
                """
                {"issuer":"$issuer","authorization_endpoint":"https://idp.example/authorize",
                 "token_endpoint":"https://idp.example/token",$userInfoMember
                 "jwks_uri":"$jwksUri"}
                """.trimIndent(),
                HttpStatusCode.OK,
                json,
            )
            "https://idp.example/token" -> respond(
                if (idToken == null) {
                    """{"access_token":"idp-access-token","token_type":"Bearer"}"""
                } else {
                    """{"access_token":"idp-access-token","token_type":"Bearer","id_token":"$idToken"}"""
                },
                HttpStatusCode.OK,
                json,
            )
            "https://idp.example/userinfo" -> respond(userInfoJson, HttpStatusCode.OK, json)
            else -> respond("unexpected IdP request: ${request.url}", HttpStatusCode.InternalServerError)
        }
    }

/** The `kid` under which [withJwksServer] publishes the test signing key. */
private const val TEST_SIGNING_KID = "test-signing-key"

/** The RSA key pair the test IdP signs its id_tokens with. */
private val testSigningKeys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

/**
 * Sign an id_token for the client `test-client-id` with [testSigningKeys], valid for a minute.
 *
 * @param issuer The `iss` claim, which must equal the discovery document's issuer.
 * @param claims Further claims: `email`, `email_verified`, `xms_edov` and the like.
 */
private fun signTestIdToken(issuer: String, claims: Map<String, Any>): String {
    val builder = JWT.create()
        .withKeyId(TEST_SIGNING_KID)
        .withIssuer(issuer)
        .withAudience("test-client-id")
        .withSubject("u1")
        .withIssuedAt(Date())
        .withExpiresAt(Date(System.currentTimeMillis() + 60_000))
    claims.forEach { (name, value) ->
        when (value) {
            is Boolean -> builder.withClaim(name, value)
            is String -> builder.withClaim(name, value)
            else -> error("unsupported test claim type for '$name'")
        }
    }
    return builder.sign(
        Algorithm.RSA256(testSigningKeys.public as RSAPublicKey, testSigningKeys.private as RSAPrivateKey),
    )
}

/**
 * Serve [testSigningKeys]' public key as a JWKS on a loopback port for the duration of [block],
 * since the server fetches signing keys through `URLConnection` rather than its mockable HTTP
 * client.
 *
 * @param keyIssuer The issuer the key's entry names, as Entra ID's do, or `null` for none.
 * @param block Receives the JWKS URL.
 */
private fun <R> withJwksServer(keyIssuer: String? = null, block: (jwksUri: String) -> R): R {
    val publicKey = testSigningKeys.public as RSAPublicKey
    /** The unsigned bytes of [value] in unpadded Base64url, as a JWKS writes a key's numbers. */
    fun base64Url(value: BigInteger): String =
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
    val issuerMember = if (keyIssuer == null) "" else ",\"issuer\":\"$keyIssuer\""
    val jwks = """{"keys":[{"kty":"RSA","kid":"$TEST_SIGNING_KID","use":"sig","alg":"RS256",""" +
        """"n":"${base64Url(publicKey.modulus)}","e":"${base64Url(publicKey.publicExponent)}"$issuerMember}]}"""
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/jwks") { exchange ->
        val bytes = jwks.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        return block("http://127.0.0.1:${server.address.port}/jwks")
    } finally {
        server.stop(0)
    }
}

/**
 * Integration tests for the `/auth` route group, verifying login discovery, JWT
 * session endpoints, and the health route staying public. That every protected API route needs
 * a valid token is checked by [cz.pizavo.omnisign.plugins.RoutingTest].
 *
 * Tests run in a [testApplication] with [AuthConfig] injected via a custom [ServerConfig]
 * so no real IdP is required.
 */
class AuthRoutesTest : FunSpec({
	
	val jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive()
	val authConfig = AuthConfig(
		enabled = true,
		providers = emptyList(),
		session = SessionConfig(
			algorithm = JwtAlgorithmType.HS512,
			issuer = "omnisign",
			audience = "omnisign-api",
			tokenExpirySeconds = 3600,
		),
	)

	/** The secrets of a test server: the JWT secret and the given [oidcClientSecrets], by provider name. */
	fun authTestSecrets(oidcClientSecrets: Map<String, Sensitive<String>> = emptyMap()) =
		ServerSecrets(
			jwtSecret = jwtSecret,
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = oidcClientSecrets,
		)
	val githubClientSecret = "test-client-secret".sensitive()
	
	test("GET /auth/login returns 503 when no providers are configured") {
		testApplication {
			application { module(authTestConfig(authConfig), authTestSecrets()) }
			val response = client.get("/auth/login")
			response.status shouldBe HttpStatusCode.ServiceUnavailable
		}
	}
	
	test("GET /auth/session returns 401 without a token") {
		testApplication {
			application { module(authTestConfig(authConfig), authTestSecrets()) }
			val response = client.get("/auth/session")
			response.status shouldBe HttpStatusCode.Unauthorized
		}
	}
	
	test("GET /auth/session returns 401 with a malformed bearer token") {
		testApplication {
			application { module(authTestConfig(authConfig), authTestSecrets()) }
			val response = client.get("/auth/session") {
				bearerAuth("not-a-valid-jwt")
			}
			response.status shouldBe HttpStatusCode.Unauthorized
		}
	}
	
	test("GET /auth/session returns 200 with a valid JWT") {
		testApplication {
			application { module(authTestConfig(authConfig), authTestSecrets()) }
			
			val jwtService = JwtSessionService(authConfig.session, jwtSecret)
			val principal = AuthenticatedPrincipal(
				userId = "u1",
				email = "user@example.com",
				displayName = "Test User",
				providerName = "test",
				authTime = kotlin.time.Clock.System.now(),
			)
			val token = jwtService.issue(principal).shouldNotBeNull().token
			
			val response = client.get("/auth/session") {
				bearerAuth(token)
			}
			response.status shouldBe HttpStatusCode.OK
			
			val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
			body["email"]?.jsonPrimitive?.content shouldBe "user@example.com"
			body["providerName"]?.jsonPrimitive?.content shouldBe "test"
		}
	}
	
	test("POST /auth/logout always returns 204") {
		testApplication {
			application { module(authTestConfig(authConfig), authTestSecrets()) }
			val response = client.post("/auth/logout")
			response.status shouldBe HttpStatusCode.NoContent
		}
	}

	test("POST /auth/refresh returns 400 when the JSON body is missing") {
		withTempSessionsDb {
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }
				val response = client.post("/auth/refresh")
				response.status shouldBe HttpStatusCode.BadRequest
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "MISSING_REFRESH_TOKEN"
			}
		}
	}

	test("POST /auth/refresh returns 401 for an unknown refresh token") {
		withTempSessionsDb {
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }
				val response = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"never-issued-by-this-server"}""")
				}
				response.status shouldBe HttpStatusCode.Unauthorized
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "INVALID_REFRESH_TOKEN"
			}
		}
	}

	test("POST /auth/refresh returns a new access+refresh pair for a valid refresh token") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val principal = AuthenticatedPrincipal(
					userId = "u3",
					email = "refresh@example.com",
					displayName = "Refresh User",
					providerName = "test",
					authTime = Clock.System.now(),
				)
				val refresh = runBlocking { store.issue(principal, 1.days) }

				val response = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				response.status shouldBe HttpStatusCode.OK

				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["token"]?.jsonPrimitive?.content.shouldNotBeBlank()
				body["refreshToken"]?.jsonPrimitive?.content.shouldNotBeBlank()
				body["refreshToken"]?.jsonPrimitive?.content shouldNotBe refresh.token
			}
		}
	}

	test("POST /auth/refresh rotates: the consumed refresh token cannot be reused") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val principal = AuthenticatedPrincipal(
					userId = "u-rotate",
					email = "rotate@example.com",
					displayName = null,
					providerName = "test",
					authTime = Clock.System.now(),
				)
				val refresh = runBlocking { store.issue(principal, 1.days) }

				val first = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				first.status shouldBe HttpStatusCode.OK

				val second = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				second.status shouldBe HttpStatusCode.Unauthorized
				val body = Json.parseToJsonElement(second.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "INVALID_REFRESH_TOKEN"
			}
		}
	}

	test("POST /auth/refresh rejects a refresh token whose authTime exceeds maxSessionSeconds") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val tooOldAuthTime = Clock.System.now() -
						(authConfig.session.maxSessionSeconds + 60).seconds
				val expiredSessionPrincipal = AuthenticatedPrincipal(
					userId = "u-expired",
					email = "stale@example.com",
					displayName = null,
					providerName = "test",
					authTime = tooOldAuthTime,
				)
				val refresh = runBlocking { store.issue(expiredSessionPrincipal, 1.days) }

				val response = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				response.status shouldBe HttpStatusCode.Unauthorized
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "SESSION_EXPIRED"
			}
		}
	}

	test("POST /auth/refresh preserves the original authTime across the rotated tokens") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val jwtService = JwtSessionService(authConfig.session, jwtSecret)
				val originalAuthTime = Clock.System.now() - 30.minutes
				val principal = AuthenticatedPrincipal(
					userId = "u-stable",
					email = "stable@example.com",
					displayName = null,
					providerName = "test",
					authTime = originalAuthTime,
				)
				val refresh = runBlocking { store.issue(principal, 1.days) }

				val response = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				response.status shouldBe HttpStatusCode.OK

				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				val refreshedAccessToken = body["token"]!!.jsonPrimitive.content
				val refreshedPrincipal = jwtService.verify(refreshedAccessToken)
				refreshedPrincipal shouldNotBe null
				refreshedPrincipal!!.authTime.epochSeconds shouldBe originalAuthTime.epochSeconds
			}
		}
	}

	test("POST /auth/logout deletes the supplied refresh token") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val principal = AuthenticatedPrincipal(
					userId = "u-logout",
					email = "logout@example.com",
					displayName = null,
					providerName = "test",
					authTime = Clock.System.now(),
				)
				val refresh = runBlocking { store.issue(principal, 1.days) }

				val logout = client.post("/auth/logout") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				logout.status shouldBe HttpStatusCode.NoContent

				val refreshAttempt = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				refreshAttempt.status shouldBe HttpStatusCode.Unauthorized
			}
		}
	}

	test("health endpoint is always accessible without authentication") {
		testApplication {
			application { module(authTestConfig(authConfig), authTestSecrets()) }
			val response = client.get("/api/v1/health")
			response.status shouldBe HttpStatusCode.OK
		}
	}

	val oauthStateSecret = "oauth-state-secret-padded-to-at-least-64-bytes-for-hmac-nonce-key!".sensitive()

	/** [authConfig] with GitHub as the only provider, open to every email domain, with or without PKCE. */
	fun oidcAuthConfig(pkceEnabled: Boolean) = authConfig.copy(
		providers = listOf(
			OidcProviderConfig(
				name = "github",
				preset = SsoProviderPreset.GITHUB,
				clientId = "test-client-id",
				allowedEmailDomains = listOf("*"),
				pkce = pkceEnabled,
			),
		),
		oauthStateSecret = oauthStateSecret,
	)

	/**
	 * A client that follows no redirects and keeps the cookies the server sets, as a browser does,
	 * so that a login it starts at `/auth/redirect` can complete at the callback.
	 */
	fun ApplicationTestBuilder.browser() = createClient {
		followRedirects = false
		install(HttpCookies)
	}

	/**
	 * Send the cookie the redirect leg sets for [state], for a login whose `state` the spec made
	 * itself instead of starting the login at `/auth/redirect`.
	 */
	fun HttpRequestBuilder.loginCookie(state: String) {
		header(HttpHeaders.Cookie, "${loginFlowCookieName(state, secure = false)}=1")
	}

	test("OIDC /auth/redirect appends code_challenge and code_challenge_method=S256 when PKCE is enabled") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(oidcAuthConfig(pkceEnabled = true)), authTestSecrets(mapOf("github" to githubClientSecret))) }

				val noRedirectClient = createClient {
					followRedirects = false
				}
				val response = noRedirectClient.get("/auth/redirect/github")
				response.status shouldBe HttpStatusCode.Found

				val location = response.headers["Location"]
				location.shouldNotBeNull()
				val locUrl = Url(location)
				val challenge = locUrl.parameters["code_challenge"]
				val method = locUrl.parameters["code_challenge_method"]
				val state = locUrl.parameters["state"]
				challenge.shouldNotBeNull()
				challenge.shouldNotBeBlank()
				method shouldBe "S256"
				state.shouldNotBeNull()
				state.shouldNotBeBlank()

				val verifierStore = ExposedPkceVerifierStore(connectSessionsDb(tempDb))
				val storedVerifier = verifierStore.consume(state)
				storedVerifier.shouldNotBeNull()
				val expectedChallenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
					MessageDigest.getInstance("SHA-256")
						.digest(storedVerifier.toByteArray(Charsets.US_ASCII)),
				)
				challenge shouldBe expectedChallenge
			}
		}
	}

	test("OIDC /auth/redirect omits PKCE parameters when provider.pkce is false") {
		withTempSessionsDb {
			testApplication {
				application { module(authTestConfig(oidcAuthConfig(pkceEnabled = false)), authTestSecrets(mapOf("github" to githubClientSecret))) }

				val noRedirectClient = createClient {
					followRedirects = false
				}
				val response = noRedirectClient.get("/auth/redirect/github")
				response.status shouldBe HttpStatusCode.Found

				val location = response.headers["Location"]
				location.shouldNotBeNull()
				val locUrl = Url(location)
				locUrl.parameters["code_challenge"].shouldBeNull()
				locUrl.parameters["code_challenge_method"].shouldBeNull()
			}
		}
	}

	/**
	 * Regression test: within one call, Ktor looks the OAuth settings up for its OAuth1a branch and
	 * again for its OAuth2 branch, and the verifier is single-use. When every lookup took it, the
	 * OAuth1a branch spent it and the token exchange went out with no `code_verifier`, which an IdP
	 * enforcing PKCE refuses. Only the outgoing POST shows this: the authorize URL and the verifier
	 * store, which the specs above check, were right all along.
	 */
	test("OIDC callback sends the token endpoint the verifier behind the authorize URL's code_challenge") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(oidcAuthConfig(pkceEnabled = true)),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val noRedirect = browser()

				val authorizeUrl = Url(noRedirect.get("/auth/redirect/github").headers["Location"]!!)
				val state = authorizeUrl.parameters["state"]
				state.shouldNotBeNull()

				val callback = noRedirect.get("/auth/callback/github") {
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}
				callback.status shouldBe HttpStatusCode.OK

				val verifier = tokenRequests.single()["code_verifier"]
				verifier.shouldNotBeNull()
				val expectedChallenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
					MessageDigest.getInstance("SHA-256")
						.digest(verifier.toByteArray(Charsets.US_ASCII)),
				)
				authorizeUrl.parameters["code_challenge"] shouldBe expectedChallenge
			}
		}
	}

	test("OIDC callback sends the token endpoint no verifier when provider.pkce is false") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(oidcAuthConfig(pkceEnabled = false)),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val noRedirect = browser()

				val state = Url(noRedirect.get("/auth/redirect/github").headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val callback = noRedirect.get("/auth/callback/github") {
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}
				callback.status shouldBe HttpStatusCode.OK

				tokenRequests.single()["code_verifier"].shouldBeNull()
			}
		}
	}

	/** A `state` the server under test would have issued [age] ago, as [agedOAuthState] writes it. */
	fun agedState(age: Duration): String = agedOAuthState(oauthStateSecret, age)

	/**
	 * Regression test: Ktor's nonce manager accepts a `state` for one minute unless told
	 * otherwise, so a user who took longer than that at the IdP, typing a password and approving
	 * an MFA prompt, came back to a bare `401` while the PKCE verifier was still valid.
	 */
	test("OIDC callback accepts a state issued 90 seconds ago and sends the verifier stored for it") {
		withTempSessionsDb { tempDb ->
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(oidcAuthConfig(pkceEnabled = true)),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val database = connectSessionsDb(tempDb)
				val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
				val state = agedState(90.seconds)
				val challenge = pkce.begin(state)

				val callback = createClient { followRedirects = false }.get("/auth/callback/github") {
					loginCookie(state)
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}

				callback.status shouldBe HttpStatusCode.OK
				val verifier = tokenRequests.single()["code_verifier"]
				verifier.shouldNotBeNull()
				pkce.challengeFor(verifier) shouldBe challenge.challenge
			}
		}
	}

	test("OIDC callback refuses a state older than the login flow's lifetime and leaves its verifier unspent") {
		withTempSessionsDb { tempDb ->
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(oidcAuthConfig(pkceEnabled = true)),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val database = connectSessionsDb(tempDb)
				val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
				val state = agedState(LOGIN_FLOW_TTL + 1.seconds)
				pkce.begin(state)

				val callback = createClient { followRedirects = false }.get("/auth/callback/github") {
					loginCookie(state)
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}

				callback.status shouldBe HttpStatusCode.Unauthorized
				tokenRequests.shouldBeEmpty()
				pkce.consume(state).shouldNotBeNull()
			}
		}
	}

	test("OIDC callback refuses a valid state with no verifier left instead of exchanging the code without one") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(oidcAuthConfig(pkceEnabled = true)),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val state = agedState(1.seconds)

				val callback = createClient { followRedirects = false }.get("/auth/callback/github") {
					loginCookie(state)
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}

				callback.status shouldBe HttpStatusCode.Unauthorized
				tokenRequests.shouldBeEmpty()
			}
		}
	}

	test("OIDC callback refuses a state replayed after its first callback spent the verifier") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(oidcAuthConfig(pkceEnabled = true)),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val noRedirect = createClient { followRedirects = false }
				val state = Url(noRedirect.get("/auth/redirect/github").headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val statuses = List(2) {
					noRedirect.get("/auth/callback/github") {
						loginCookie(state)
						url {
							parameters.append("code", "authorization-code-from-idp")
							parameters.append("state", state)
						}
					}.status
				}

				statuses shouldBe listOf(HttpStatusCode.OK, HttpStatusCode.Unauthorized)
				tokenRequests.size shouldBe 1
				tokenRequests.single()["code_verifier"].shouldNotBeNull()
			}
		}
	}

	test("server refuses to start when an OIDC provider is configured without auth.oauthStateSecret") {
		withTempSessionsDb {
			val failure = shouldThrowAny {
				testApplication {
					application {
						module(
							authTestConfig(oidcAuthConfig(pkceEnabled = true).copy(oauthStateSecret = null)),
							authTestSecrets(mapOf("github" to githubClientSecret)),
						)
					}
					startApplication()
				}
			}

			generateSequence(failure) { it.cause }
				.any { it.message.orEmpty().contains("auth.oauthStateSecret is required") } shouldBe true
		}
	}

	test("server refuses to start when an OIDC provider is configured with an auth.oauthStateSecret under 64 bytes") {
		withTempSessionsDb {
			val shortKey = oidcAuthConfig(pkceEnabled = true).copy(oauthStateSecret = "k".repeat(63).sensitive())
			val failure = shouldThrowAny {
				testApplication {
					application {
						module(authTestConfig(shortKey), authTestSecrets(mapOf("github" to githubClientSecret)))
					}
					startApplication()
				}
			}

			generateSequence(failure) { it.cause }.any {
				it.message.orEmpty().contains("auth.oauthStateSecret must be at least 64 bytes") &&
					it.message.orEmpty().contains("got 63")
			} shouldBe true
		}
	}

	test("a server with a 64-byte auth.oauthStateSecret starts and sends the browser to the provider") {
		withTempSessionsDb {
			val key = oidcAuthConfig(pkceEnabled = true).copy(oauthStateSecret = "k".repeat(64).sensitive())
			testApplication {
				application { module(authTestConfig(key), authTestSecrets(mapOf("github" to githubClientSecret))) }

				browser().get("/auth/redirect/github").status shouldBe HttpStatusCode.Found
			}
		}
	}

	test("server refuses to start when OMNISIGN_JWT_SECRET is shorter than 64 bytes") {
		withTempSessionsDb {
			val shortSecret = authTestSecrets().copy(jwtSecret = "s".repeat(63).sensitive())
			val failure = shouldThrowAny {
				testApplication {
					application { module(authTestConfig(authConfig), shortSecret) }
					startApplication()
				}
			}

			generateSequence(failure) { it.cause }.any {
				it.message.orEmpty().contains("OMNISIGN_JWT_SECRET must be at least 64 bytes") &&
					it.message.orEmpty().contains("got 63")
			} shouldBe true
		}
	}

	test("server refuses to start with a session algorithm it does not implement") {
		withTempSessionsDb {
			val es256 = authConfig.copy(session = authConfig.session.copy(algorithm = JwtAlgorithmType.ES256))
			val failure = shouldThrowAny {
				testApplication {
					application { module(authTestConfig(es256), authTestSecrets()) }
					startApplication()
				}
			}

			generateSequence(failure) { it.cause }
				.any { it.message.orEmpty().contains("Algorithm ES256 is an asymmetric key-pair type") } shouldBe true
		}
	}

	test("a server with sign-in off starts, whatever algorithm its auth.session names, as it reads no secret") {
		withTempSessionsDb {
			val es256Off = authConfig.copy(
				enabled = false,
				session = authConfig.session.copy(algorithm = JwtAlgorithmType.ES256),
			)
			testApplication {
				application { module(authTestConfig(es256Off), authTestSecrets().copy(jwtSecret = null)) }

				client.get("/auth/login").status shouldBe HttpStatusCode.ServiceUnavailable
			}
		}
	}

	test("a server with a 64-byte OMNISIGN_JWT_SECRET starts and accepts the tokens it signs") {
		withTempSessionsDb {
			val secret = "s".repeat(64).sensitive()
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets().copy(jwtSecret = secret)) }
				val token = JwtSessionService(authConfig.session, secret).issue(
					AuthenticatedPrincipal(
						userId = "u1",
						email = "user@example.com",
						displayName = "Test User",
						providerName = "test",
						authTime = kotlin.time.Clock.System.now(),
					),
				).shouldNotBeNull().token

				client.get("/auth/session") { bearerAuth(token) }.status shouldBe HttpStatusCode.OK
			}
		}
	}

	/**
	 * Regression test: `/auth/callback/{name}` must live inside the same
	 * `authenticate("oidc-{name}") { }` block as `/auth/redirect/{name}`.
	 *
	 * Ktor attaches the OAuth token-exchange interceptor only to routes enclosed by that
	 * block. A callback mounted outside it never exchanges the authorization code, so
	 * `call.principal<OAuthAccessTokenResponse.OAuth2>()` is always `null` and every OIDC
	 * login dies with `401 OAUTH_FAILED` — the entire authorization-code flow is unreachable
	 * past the IdP redirect.
	 *
	 * Calling the callback with **no** `code` parameter isolates that wiring without needing
	 * a live or mocked IdP: `oauth2HandleCallback()` finds no code, yields
	 * `AuthenticationFailedCause.NoCredentials`, and — because that is not an
	 * `AuthenticationFailedCause.Error` — Ktor issues the authorize challenge instead. So a
	 * `302` to the IdP proves the interceptor ran, whereas the unwired route answers `401`.
	 * The happy-path exchange is covered separately where an IdP can be substituted.
	 */
	test("OIDC /auth/callback is enclosed by its authenticate block so Ktor runs the OAuth interceptor") {
		withTempSessionsDb {
			testApplication {
				application { module(authTestConfig(oidcAuthConfig(pkceEnabled = true)), authTestSecrets(mapOf("github" to githubClientSecret))) }

				val noRedirectClient = createClient {
					followRedirects = false
				}
				val response = noRedirectClient.get("/auth/callback/github")

				response.status shouldBe HttpStatusCode.Found
				val location = response.headers["Location"]
				location.shouldNotBeNull()
				location shouldStartWith OidcDiscoveryService.GITHUB_AUTHORIZATION_URL
				Url(location).parameters["state"].shouldNotBeBlank()
			}
		}
	}

	/**
	 * [authConfig] with GitHub as the only provider, which signs in users of [allowedEmailDomains], and with
	 * [allowedRedirectUris] as the pages a login may return to.
	 */
	fun callbackAuthConfig(
		allowedRedirectUris: List<String> = emptyList(),
		allowedEmailDomains: List<String> = listOf("*"),
		assumeEmailVerified: Boolean = false,
	) = authConfig.copy(
		providers = listOf(
			OidcProviderConfig(
				name = "github",
				preset = SsoProviderPreset.GITHUB,
				clientId = "test-client-id",
				allowedEmailDomains = allowedEmailDomains,
				assumeEmailVerified = assumeEmailVerified,
			),
		),
		oauthStateSecret = oauthStateSecret,
		allowedRedirectUris = allowedRedirectUris,
	)

	test("OIDC callback issues a hand-off code and 302s back to returnTo (happy path)") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedRedirectUris = listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO),
					)
				}
				val noRedirect = browser()

				val redirect = noRedirect.get("/auth/redirect/github") {
					url {
						parameters.append("returnTo", "https://app.example.com/")
						parameters.append("handoffChallenge", "challenge-value")
					}
				}
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val callback = noRedirect.get("/auth/callback/github") {
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}
				callback.status shouldBe HttpStatusCode.Found
				val location = callback.headers["Location"]
				location.shouldNotBeNull()
				location shouldStartWith "https://app.example.com/"
				Url(location).parameters["code"].shouldNotBeBlank()
			}
		}
	}

	/** How many hand-off codes the sessions database at [db] holds. */
	fun handoffCodeCount(db: File): Int =
		DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { connection ->
			connection.createStatement().use { statement ->
				statement.executeQuery("SELECT COUNT(*) FROM handoff_codes").use { rows ->
					rows.next()
					rows.getInt(1)
				}
			}
		}

	test("OIDC callback refuses a parked returnTo missing from allowedRedirectUris and issues no code") {
		withTempSessionsDb { tempDb ->
			val database = connectSessionsDb(tempDb)
			val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
			ExposedHandoffCodeStore(database, pkce).initSchema()
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedRedirectUris = listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO),
					)
				}
				val noRedirect = browser()

				val redirect = noRedirect.get("/auth/redirect/github")
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()
				ExposedLoginRequestStore(database).also { it.initSchema() }.put(
					state, LoginRequest("https://attacker.example/", "challenge-value"), LOGIN_FLOW_TTL,
				)

				val callback = noRedirect.get("/auth/callback/github") {
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}
				callback.status shouldBe HttpStatusCode.BadRequest
				callback.headers[HttpHeaders.Location].shouldBeNull()
				Json.parseToJsonElement(callback.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldBe
					"REDIRECT_URI_NOT_ALLOWED"
			}
			handoffCodeCount(tempDb) shouldBe 0
		}
	}

	test("OIDC callback with no parked hand-off returns a session as JSON without the refresh cookie") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig()),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO),
					)
				}
				val noRedirect = browser()

				val redirect = noRedirect.get("/auth/redirect/github")
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val callback = noRedirect.get("/auth/callback/github") {
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}
				callback.status shouldBe HttpStatusCode.OK
				val body = Json.parseToJsonElement(callback.bodyAsText()).jsonObject
				body["token"]?.jsonPrimitive?.content.shouldNotBeBlank()
				body["refreshToken"]?.jsonPrimitive?.content.shouldNotBeBlank()
				callback.headers.getAll(HttpHeaders.SetCookie).orEmpty()
					.filter { it.startsWith("$REFRESH_TOKEN_COOKIE=") }.shouldBeEmpty()
			}
		}
	}

	/**
	 * Start a login at `/auth/redirect/` and [provider] from [client] and return the `state` it was issued.
	 */
	suspend fun startLogin(client: HttpClient, provider: String = "github"): String {
		val state = Url(client.get("/auth/redirect/$provider").headers["Location"]!!).parameters["state"]
		state.shouldNotBeNull()
		return state
	}

	/**
	 * Return to `/auth/callback/` and [provider] from [client] with [state] and a code the mocked IdP accepts.
	 */
	suspend fun finishLogin(client: HttpClient, state: String, provider: String = "github"): HttpResponse =
		client.get("/auth/callback/$provider") {
			url {
				parameters.append("code", "authorization-code-from-idp")
				parameters.append("state", state)
			}
		}

	/**
	 * Return to `/auth/callback/github` from [client] with [state] and a code the mocked IdP accepts,
	 * sending a cookie named [cookieName] as the only login cookie.
	 */
	suspend fun finishLoginWithCookie(client: HttpClient, state: String, cookieName: String): HttpResponse =
		client.get("/auth/callback/github") {
			url {
				parameters.append("code", "authorization-code-from-idp")
				parameters.append("state", state)
			}
			header(HttpHeaders.Cookie, "$cookieName=1")
		}

	test("OIDC /auth/redirect sets a cookie for its state, on the root path and as long-lived as the state") {
		withTempSessionsDb {
			testApplication {
				application {
					module(authTestConfig(callbackAuthConfig()), authTestSecrets(mapOf("github" to githubClientSecret)))
				}

				val redirect = createClient { followRedirects = false }.get("/auth/redirect/github")
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val cookie = redirect.headers.getAll(HttpHeaders.SetCookie).orEmpty()
					.single { it.startsWith("${loginFlowCookieName(state, secure = false)}=") }
				cookie shouldContain Regex("(^|; )Path=/(;|$)")
				cookie shouldContain "Max-Age=${LOGIN_FLOW_TTL.inWholeSeconds}"
				cookie shouldContain "HttpOnly"
				cookie shouldContain "SameSite=Lax"
				cookie shouldNotContain "Secure"
			}
		}
	}

	test("OIDC /auth/redirect names the login cookie __Host- and marks it Secure behind a TLS-terminating proxy") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig()).copy(
							proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")),
						),
						authTestSecrets(mapOf("github" to githubClientSecret)),
					)
				}

				val redirect = createClient { followRedirects = false }.get("/auth/redirect/github")
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val cookie = redirect.headers.getAll(HttpHeaders.SetCookie).orEmpty()
					.single { it.startsWith("${loginFlowCookieName(state, secure = true)}=") }
				cookie shouldStartWith "__Host-"
				cookie shouldContain "Secure"
				cookie shouldContain Regex("(^|; )Path=/(;|$)")
			}
		}
	}

	test("behind a TLS-terminating proxy the callback takes only the __Host- login cookie") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(callbackAuthConfig()).copy(
							proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")),
						),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val client = createClient { followRedirects = false }
				val state = startLogin(client)

				finishLoginWithCookie(client, state, loginFlowCookieName(state, secure = false))
					.status shouldBe HttpStatusCode.Unauthorized
				tokenRequests.shouldBeEmpty()

				finishLoginWithCookie(client, state, loginFlowCookieName(state, secure = true))
					.status shouldBe HttpStatusCode.OK
				tokenRequests.size shouldBe 1
			}
		}
	}

	test("behind a TLS-terminating proxy the callback clears the __Host- cookie of the login it accepts") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig()).copy(
							proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")),
						),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO),
					)
				}
				val client = createClient { followRedirects = false }
				val state = startLogin(client)
				val cookieName = loginFlowCookieName(state, secure = true)

				val callback = finishLoginWithCookie(client, state, cookieName)

				callback.status shouldBe HttpStatusCode.OK
				val cleared = callback.headers.getAll(HttpHeaders.SetCookie).orEmpty()
					.single { it.startsWith("$cookieName=") }
				cleared shouldContain "Max-Age=0"
				cleared shouldContain "Secure"
				cleared shouldContain Regex("(^|; )Path=/(;|$)")
			}
		}
	}

	test("each of two providers completes its own logins, with its own client") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				val first = callbackAuthConfig().providers.filterIsInstance<OidcProviderConfig>().single()
				application {
					module(
						authTestConfig(
							callbackAuthConfig().copy(
								providers = listOf(first, first.copy(name = "staff", clientId = "staff-client-id")),
							),
						),
						authTestSecrets(mapOf("github" to githubClientSecret, "staff" to "staff-secret".sensitive())),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}

				listOf("github", "staff").forEach { provider ->
					val browser = browser()
					withClue(provider) {
						finishLogin(browser, startLogin(browser, provider), provider).status shouldBe HttpStatusCode.OK
					}
				}

				tokenRequests.map { it["client_id"] } shouldBe listOf("test-client-id", "staff-client-id")
			}
		}
	}

	test("OIDC callback refuses a state from a login another browser started, before exchanging its code") {
		withTempSessionsDb { tempDb ->
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(callbackAuthConfig()),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val state = startLogin(browser())

				val callback = finishLogin(browser(), state)

				callback.status shouldBe HttpStatusCode.Unauthorized
				tokenRequests.shouldBeEmpty()
				val database = connectSessionsDb(tempDb)
				val verifiers = ExposedPkceVerifierStore(database).also { it.initSchema() }
				PkceService(verifiers).consume(state).shouldNotBeNull()
			}
		}
	}

	test("OIDC callback refused for a missing login cookie logs a warning naming the provider") {
		withTempSessionsDb {
			val appender = ListAppender<ILoggingEvent>().apply { start() }
			val plugins = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
			plugins.addAppender(appender)
			try {
				testApplication {
					application {
						module(
							authTestConfig(callbackAuthConfig()),
							authTestSecrets(mapOf("github" to githubClientSecret)),
							githubIdpMockEngine(OCTOCAT_USER_INFO),
						)
					}
					val state = startLogin(browser())

					finishLogin(browser(), state).status shouldBe HttpStatusCode.Unauthorized
				}
			} finally {
				plugins.detachAppender(appender)
			}

			val warning = appender.list.single { "lacks the cookie set when the login started" in it.formattedMessage }
			warning.level shouldBe Level.WARN
			warning.formattedMessage shouldContain "provider 'github'"
		}
	}

	test("OIDC callback refuses a state when the browser holds only the cookie of another login") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(callbackAuthConfig()),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val browser = browser()
				startLogin(browser)
				val foreignState = startLogin(browser())

				val callback = finishLogin(browser, foreignState)

				callback.status shouldBe HttpStatusCode.Unauthorized
				tokenRequests.shouldBeEmpty()
			}
		}
	}

	test("OIDC callback clears the cookie of the login it accepts") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig()),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO),
					)
				}
				val browser = browser()
				val state = startLogin(browser)

				val callback = finishLogin(browser, state)

				callback.status shouldBe HttpStatusCode.OK
				val cleared = callback.headers.getAll(HttpHeaders.SetCookie).orEmpty()
					.single { it.startsWith("${loginFlowCookieName(state, secure = false)}=") }
				cleared shouldContain "Max-Age=0"
				cleared shouldContain Regex("(^|; )Path=/(;|$)")
			}
		}
	}

	test("two logins started in one browser both complete, each with a cookie of its own") {
		withTempSessionsDb {
			testApplication {
				val tokenRequests = mutableListOf<Parameters>()
				application {
					module(
						authTestConfig(callbackAuthConfig()),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, tokenRequests),
					)
				}
				val browser = browser()
				val first = startLogin(browser)
				val second = startLogin(browser)

				val statuses = listOf(first, second).map { finishLogin(browser, it).status }

				statuses shouldBe listOf(HttpStatusCode.OK, HttpStatusCode.OK)
				tokenRequests.size shouldBe 2
			}
		}
	}

	test("OIDC callback rejects a user whose email domain is not in allowedEmailDomains") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("other.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO),
					)
				}
				val noRedirect = browser()

				val redirect = noRedirect.get("/auth/redirect/github")
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val callback = noRedirect.get("/auth/callback/github") {
					url {
						parameters.append("code", "authorization-code-from-idp")
						parameters.append("state", state)
					}
				}
				callback.status shouldBe HttpStatusCode.Forbidden
				val body = Json.parseToJsonElement(callback.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "DOMAIN_NOT_ALLOWED"
			}
		}
	}

	/**
	 * Walk a login through [provider]: start it at `/auth/redirect`, then hit the callback with
	 * the `state` the redirect issued and a code the mocked IdP accepts.
	 *
	 * @return The callback's response.
	 */
	suspend fun ApplicationTestBuilder.completeLogin(provider: String): HttpResponse {
		val noRedirect = browser()
		val redirect = noRedirect.get("/auth/redirect/$provider")
		val state = Url(redirect.headers["Location"]!!).parameters["state"]
		state.shouldNotBeNull()
		return noRedirect.get("/auth/callback/$provider") {
			url {
				parameters.append("code", "authorization-code-from-idp")
				parameters.append("state", state)
			}
		}
	}

	/** The `error` code of an [ApiError][cz.pizavo.omnisign.api.model.responses.ApiError] body. */
	suspend fun HttpResponse.errorCode(): String? =
		Json.parseToJsonElement(bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content

	test("OIDC callback admits a GitHub user whose address the account's email list marks verified") {
		withTempSessionsDb {
			testApplication {
				val requestedUrls = mutableListOf<String>()
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("example.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(
							OCTOCAT_USER_INFO,
							emailsJson = octocatEmails(verified = true),
							requestedUrls = requestedUrls,
						),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.OK
				requestedUrls shouldContain OidcUserInfoService.GITHUB_USER_EMAILS_API_URL
			}
		}
	}

	test("OIDC callback refuses a GitHub user whose address the email list marks unverified, even when assumed verified") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(
							callbackAuthConfig(allowedEmailDomains = listOf("example.com"), assumeEmailVerified = true),
						),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(OCTOCAT_USER_INFO, emailsJson = octocatEmails(verified = false)),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
			}
		}
	}

	test("OIDC callback refuses a GitHub user whose email list cannot be read, as without the user:email scope") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("example.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(
							OCTOCAT_USER_INFO,
							emailsJson = """{"message":"Not Found"}""",
							emailsStatus = HttpStatusCode.NotFound,
						),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
			}
		}
	}

	test("OIDC callback admits a GitHub user whose email list cannot be read when the provider assumes verification") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(
							callbackAuthConfig(allowedEmailDomains = listOf("example.com"), assumeEmailVerified = true),
						),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(
							OCTOCAT_USER_INFO,
							emailsJson = """{"message":"Not Found"}""",
							emailsStatus = HttpStatusCode.NotFound,
						),
					)
				}

				completeLogin("github").status shouldBe HttpStatusCode.OK
			}
		}
	}

	test("OIDC callback does not read GitHub's email list under the wildcard") {
		withTempSessionsDb {
			testApplication {
				val requestedUrls = mutableListOf<String>()
				application {
					module(
						authTestConfig(callbackAuthConfig()),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(
							OCTOCAT_USER_INFO,
							emailsJson = octocatEmails(verified = false),
							requestedUrls = requestedUrls,
						),
					)
				}

				completeLogin("github").status shouldBe HttpStatusCode.OK
				requestedUrls shouldNotContain OidcUserInfoService.GITHUB_USER_EMAILS_API_URL
			}
		}
	}

	val privateUserInfo = """{"id":67890,"login":"hubber","email":null,"name":"The Hubber"}"""

	/**
	 * A GitHub account's email list holding a verified personal address, its primary one, and a
	 * private address in `example.com`.
	 *
	 * @param companyVerified The `verified` flag of the address in `example.com`.
	 */
	fun hubberEmails(companyVerified: Boolean) =
		"""[{"email":"me@personal.example","verified":true,"primary":true,"visibility":"public"},""" +
			"""{"email":"dev@example.com","verified":$companyVerified,"primary":false,"visibility":"private"}]"""

	/**
	 * The address the session minted by a successful [callback] carries, read back through
	 * `GET /auth/session` with the access token the callback returned.
	 */
	suspend fun ApplicationTestBuilder.sessionEmail(callback: HttpResponse): String? {
		val token = Json.parseToJsonElement(callback.bodyAsText()).jsonObject["token"]?.jsonPrimitive?.content
		token.shouldNotBeNull()
		val session = client.get("/auth/session") { bearerAuth(token) }
		session.status shouldBe HttpStatusCode.OK
		return Json.parseToJsonElement(session.bodyAsText()).jsonObject["email"]?.jsonPrimitive?.content
	}

	test("OIDC callback signs a GitHub user in under a verified private address in the domains") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("example.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(privateUserInfo, emailsJson = hubberEmails(companyVerified = true)),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.OK
				sessionEmail(callback) shouldBe "dev@example.com"
			}
		}
	}

	test("OIDC callback prefers a verified address in the domains to a GitHub user's personal public one") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("example.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(
							"""{"id":67890,"login":"hubber","email":"me@personal.example","name":"The Hubber"}""",
							emailsJson = hubberEmails(companyVerified = true),
						),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.OK
				sessionEmail(callback) shouldBe "dev@example.com"
			}
		}
	}

	test("OIDC callback refuses a GitHub user whose only address in the domains is unverified, as unverified") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("example.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(privateUserInfo, emailsJson = hubberEmails(companyVerified = false)),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
			}
		}
	}

	test("OIDC callback refuses a GitHub user with no address in the domains, as outside them") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig(allowedEmailDomains = listOf("example.com"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
						githubIdpMockEngine(
							privateUserInfo,
							emailsJson = """[{"email":"me@personal.example","verified":true,"primary":true}]""",
						),
					)
				}

				val callback = completeLogin("github")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "DOMAIN_NOT_ALLOWED"
			}
		}
	}

	/** [authConfig] with an identity provider found by discovery as the only provider, named `idp`. */
	fun idpAuthConfig(
		allowedEmailDomains: List<String>,
		assumeEmailVerified: Boolean = false,
		verifyIdToken: Boolean = false,
	) = authConfig.copy(
		providers = listOf(
			OidcProviderConfig(
				name = "idp",
				clientId = "test-client-id",
				discoveryUrl = TEST_IDP_DISCOVERY_URL,
				allowedEmailDomains = allowedEmailDomains,
				verifyIdToken = verifyIdToken,
				assumeEmailVerified = assumeEmailVerified,
			),
		),
		oauthStateSecret = oauthStateSecret,
	)

	val idpSecrets = mapOf("idp" to "idp-client-secret".sensitive())

	test("server refuses to start when a provider assumes verification on Entra ID's multi-tenant endpoint") {
		withTempSessionsDb {
			val ex = shouldThrow<IllegalArgumentException> {
				testApplication {
					application {
						module(
							authTestConfig(idpAuthConfig(listOf("contoso.com"), assumeEmailVerified = true)),
							authTestSecrets(idpSecrets),
							oidcIdpMockEngine("{}", issuer = "https://login.microsoftonline.com/{tenantid}/v2.0"),
						)
					}
					startApplication()
				}
			}
			ex.message!! shouldContain "'idp'"
			ex.message!! shouldContain "xms_edov"
		}
	}

	test("OIDC callback refuses an address UserInfo marks unverified under a concrete list") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("contoso.com"))),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("""{"sub":"u1","email":"alice@contoso.com","email_verified":false}"""),
					)
				}

				val callback = completeLogin("idp")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
			}
		}
	}

	test("OIDC callback admits an address UserInfo marks verified in Cognito's string form") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("contoso.com"))),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("""{"sub":"u1","email":"alice@contoso.com","email_verified":"true"}"""),
					)
				}

				val callback = completeLogin("idp")

				callback.status shouldBe HttpStatusCode.OK
				val user = Json.parseToJsonElement(callback.bodyAsText()).jsonObject["user"]?.jsonObject
				user?.get("email")?.jsonPrimitive?.content shouldBe "alice@contoso.com"
			}
		}
	}

	test("OIDC callback refuses an address UserInfo says nothing about under a concrete list") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("contoso.com"))),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("""{"sub":"u1","email":"alice@contoso.com"}"""),
					)
				}

				val callback = completeLogin("idp")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
			}
		}
	}

	test("OIDC callback admits an address UserInfo says nothing about when the provider assumes verification") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("contoso.com"), assumeEmailVerified = true)),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("""{"sub":"u1","email":"alice@contoso.com"}"""),
					)
				}

				completeLogin("idp").status shouldBe HttpStatusCode.OK
			}
		}
	}

	test("OIDC callback admits an address UserInfo marks unverified under the wildcard") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("*"))),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("""{"sub":"u1","email":"alice@contoso.com","email_verified":false}"""),
					)
				}

				completeLogin("idp").status shouldBe HttpStatusCode.OK
			}
		}
	}

	test("OIDC callback judges the address the verified id_token signed, and puts it in the session") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					val idToken = signTestIdToken(
						"https://idp.example",
						mapOf("email" to "alice@contoso.com", "email_verified" to true),
					)
					application {
						module(
							authTestConfig(idpAuthConfig(listOf("contoso.com"), verifyIdToken = true)),
							authTestSecrets(idpSecrets),
							oidcIdpMockEngine(
								"""{"sub":"u1","email":"mallory@fabrikam.com","email_verified":true}""",
								idToken = idToken,
								jwksUri = jwksUri,
							),
						)
					}

					val callback = completeLogin("idp")

					callback.status shouldBe HttpStatusCode.OK
					val user = Json.parseToJsonElement(callback.bodyAsText()).jsonObject["user"]?.jsonObject
					user?.get("email")?.jsonPrimitive?.content shouldBe "alice@contoso.com"
				}
			}
		}
	}

	test("OIDC callback hands a browser login the address the verified id_token signed") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					val idToken = signTestIdToken(
						"https://idp.example",
						mapOf("email" to "alice@contoso.com", "email_verified" to true),
					)
					application {
						module(
							authTestConfig(
								idpAuthConfig(listOf("contoso.com"), verifyIdToken = true)
									.copy(allowedRedirectUris = listOf("https://app.example.com/")),
							),
							authTestSecrets(idpSecrets),
							oidcIdpMockEngine(
								"""{"sub":"u1","email":"mallory@fabrikam.com","email_verified":true}""",
								idToken = idToken,
								jwksUri = jwksUri,
							),
						)
					}
					val verifier = "handoff-verifier-string-kept-by-the-client"
					val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
						MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
					)
					val noRedirect = browser()

					val redirect = noRedirect.get("/auth/redirect/idp") {
						url {
							parameters.append("returnTo", "https://app.example.com/")
							parameters.append("handoffChallenge", challenge)
						}
					}
					val state = Url(redirect.headers["Location"]!!).parameters["state"]
					state.shouldNotBeNull()
					val callback = noRedirect.get("/auth/callback/idp") {
						url {
							parameters.append("code", "authorization-code-from-idp")
							parameters.append("state", state)
						}
					}
					callback.status shouldBe HttpStatusCode.Found
					val code = Url(callback.headers["Location"]!!).parameters["code"]
					code.shouldNotBeNull()

					val exchange = client.post("/auth/exchange") {
						contentType(ContentType.Application.Json)
						setBody("""{"code":"$code","codeVerifier":"$verifier"}""")
					}

					exchange.status shouldBe HttpStatusCode.OK
					val user = Json.parseToJsonElement(exchange.bodyAsText()).jsonObject["user"]?.jsonObject
					user?.get("email")?.jsonPrimitive?.content shouldBe "alice@contoso.com"
				}
			}
		}
	}

	test("OIDC callback refuses an address the verified id_token marks unverified although UserInfo vouches for it") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					val idToken = signTestIdToken(
						"https://idp.example",
						mapOf("email" to "alice@contoso.com", "email_verified" to false),
					)
					application {
						module(
							authTestConfig(idpAuthConfig(listOf("contoso.com"), verifyIdToken = true)),
							authTestSecrets(idpSecrets),
							oidcIdpMockEngine(
								"""{"sub":"u1","email":"alice@contoso.com","email_verified":true}""",
								idToken = idToken,
								jwksUri = jwksUri,
							),
						)
					}

					val callback = completeLogin("idp")

					callback.status shouldBe HttpStatusCode.Forbidden
					callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
				}
			}
		}
	}

	test("OIDC callback refuses a login whose id_token marks the address unverified without naming it, even when assumed verified") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					val idToken = signTestIdToken("https://idp.example", mapOf("email_verified" to false))
					application {
						module(
							authTestConfig(
								idpAuthConfig(listOf("contoso.com"), assumeEmailVerified = true, verifyIdToken = true),
							),
							authTestSecrets(idpSecrets),
							oidcIdpMockEngine(
								"""{"sub":"u1","email":"alice@contoso.com"}""",
								idToken = idToken,
								jwksUri = jwksUri,
							),
						)
					}

					val callback = completeLogin("idp")

					callback.status shouldBe HttpStatusCode.Forbidden
					callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
				}
			}
		}
	}

	/**
	 * Auth config with one Microsoft provider for [tenantId], by default the single tenant
	 * `contoso.onmicrosoft.com`, restricted to `contoso.com`, verifying its id_tokens.
	 */
	fun microsoftAuthConfig(tenantId: String = "contoso.onmicrosoft.com") = authConfig.copy(
		providers = listOf(
			OidcProviderConfig(
				name = "microsoft",
				preset = SsoProviderPreset.MICROSOFT,
				tenantId = tenantId,
				clientId = "test-client-id",
				allowedEmailDomains = listOf("contoso.com"),
			),
		),
		oauthStateSecret = oauthStateSecret,
	)

	val microsoftDiscoveryUrl =
		"https://login.microsoftonline.com/contoso.onmicrosoft.com/v2.0/.well-known/openid-configuration"
	val microsoftIssuer = "https://login.microsoftonline.com/00000000-0000-0000-0000-00000000c0de/v2.0"

	test("OIDC callback admits a Microsoft user whose id_token carries xms_edov") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					val idToken = signTestIdToken(
						microsoftIssuer,
						mapOf("email" to "alice@contoso.com", "xms_edov" to true),
					)
					application {
						module(
							authTestConfig(microsoftAuthConfig()),
							authTestSecrets(mapOf("microsoft" to "ms-client-secret".sensitive())),
							oidcIdpMockEngine(
								"""{"sub":"u1","email":"alice@contoso.com"}""",
								idToken = idToken,
								discoveryUrl = microsoftDiscoveryUrl,
								issuer = microsoftIssuer,
								jwksUri = jwksUri,
							),
						)
					}

					completeLogin("microsoft").status shouldBe HttpStatusCode.OK
				}
			}
		}
	}

	test("OIDC callback refuses a Microsoft user whose id_token lacks xms_edov") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					val idToken = signTestIdToken(microsoftIssuer, mapOf("email" to "alice@contoso.com"))
					application {
						module(
							authTestConfig(microsoftAuthConfig()),
							authTestSecrets(mapOf("microsoft" to "ms-client-secret".sensitive())),
							oidcIdpMockEngine(
								"""{"sub":"u1","email":"alice@contoso.com"}""",
								idToken = idToken,
								discoveryUrl = microsoftDiscoveryUrl,
								issuer = microsoftIssuer,
								jwksUri = jwksUri,
							),
						)
					}

					val callback = completeLogin("microsoft")

					callback.status shouldBe HttpStatusCode.Forbidden
					callback.errorCode() shouldBe "EMAIL_NOT_VERIFIED"
				}
			}
		}
	}

	val tenantTemplate = "https://login.microsoftonline.com/{tenantid}/v2.0"
	val organizationsDiscoveryUrl =
		"https://login.microsoftonline.com/organizations/v2.0/.well-known/openid-configuration"
	val contosoTenant = "aaaabbbb-0000-cccc-1111-dddd2222eeee"

	/**
	 * Walk a login through Microsoft's multi-tenant `organizations` endpoint, whose discovery
	 * document and signing key name Entra ID's `{tenantid}` issuer template, with an id_token
	 * that names [issuer] and carries the tenant [tid].
	 *
	 * @return The callback's status and the `error` code of its body, if any.
	 */
	fun organizationsLogin(issuer: String, tid: String): Pair<HttpStatusCode, String?> =
		withJwksServer(keyIssuer = tenantTemplate) { jwksUri ->
			lateinit var outcome: Pair<HttpStatusCode, String?>
			testApplication {
				val idToken = signTestIdToken(
					issuer,
					mapOf("tid" to tid, "email" to "alice@contoso.com", "xms_edov" to true),
				)
				application {
					module(
						authTestConfig(microsoftAuthConfig(tenantId = "organizations")),
						authTestSecrets(mapOf("microsoft" to "ms-client-secret".sensitive())),
						oidcIdpMockEngine(
							"""{"sub":"u1","email":"alice@contoso.com"}""",
							idToken = idToken,
							discoveryUrl = organizationsDiscoveryUrl,
							issuer = tenantTemplate,
							jwksUri = jwksUri,
						),
					)
				}
				val callback = completeLogin("microsoft")
				outcome = callback.status to callback.errorCode()
			}
			outcome
		}

	test("OIDC callback admits a user of any tenant through Microsoft's multi-tenant endpoint") {
		withTempSessionsDb {
			val (status, error) = organizationsLogin(
				issuer = "https://login.microsoftonline.com/$contosoTenant/v2.0",
				tid = contosoTenant,
			)

			status shouldBe HttpStatusCode.OK
			error shouldBe null
		}
	}

	test("OIDC callback refuses a multi-tenant id_token whose issuer names another tenant than its tid") {
		withTempSessionsDb {
			val (status, error) = organizationsLogin(
				issuer = "https://login.microsoftonline.com/bbbbcccc-1111-dddd-2222-eeee3333ffff/v2.0",
				tid = contosoTenant,
			)

			status shouldBe HttpStatusCode.Unauthorized
			error shouldBe "ID_TOKEN_INVALID"
		}
	}

	test("OIDC callback judges the domain before verification, so an unverified outsider learns only the domain refusal") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("contoso.com"))),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("""{"sub":"u1","email":"eve@fabrikam.com","email_verified":false}"""),
					)
				}

				val callback = completeLogin("idp")

				callback.status shouldBe HttpStatusCode.Forbidden
				callback.errorCode() shouldBe "DOMAIN_NOT_ALLOWED"
			}
		}
	}

	/** [authConfig] with GitHub as the only provider and [allowedRedirectUris] as the pages a login may return to. */
	fun handoffAuthConfig(allowedRedirectUris: List<String>) = authConfig.copy(
		providers = listOf(
			OidcProviderConfig(
				name = "github",
				preset = SsoProviderPreset.GITHUB,
				clientId = "test-client-id",
				allowedEmailDomains = listOf("*"),
			),
		),
		oauthStateSecret = oauthStateSecret,
		allowedRedirectUris = allowedRedirectUris,
	)

	test("hand-off: a login carrying returnTo parks it and redirects the browser back with a code") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application {
					module(
						authTestConfig(handoffAuthConfig(listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
					)
				}

				val noRedirect = createClient { followRedirects = false }

				val redirect = noRedirect.get("/auth/redirect/github") {
					url {
						parameters.append("returnTo", "https://app.example.com/")
						parameters.append("handoffChallenge", "challenge-value")
					}
				}
				redirect.status shouldBe HttpStatusCode.Found
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val loginStore = ExposedLoginRequestStore(connectSessionsDb(tempDb))
				val parked = loginStore.consume(state)
				parked.shouldNotBeNull()
				parked.returnTo shouldBe "https://app.example.com/"
				parked.handoffChallenge shouldBe "challenge-value"
			}
		}
	}

	test("hand-off: the redirect keeps the PKCE verifier and the parked request for the login flow's lifetime") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application {
					module(
						authTestConfig(handoffAuthConfig(listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
					)
				}
				startApplication()

				val before = Clock.System.now()
				val redirect = createClient { followRedirects = false }.get("/auth/redirect/github") {
					url {
						parameters.append("returnTo", "https://app.example.com/")
						parameters.append("handoffChallenge", "challenge-value")
					}
				}
				val after = Clock.System.now()
				val state = Url(redirect.headers["Location"]!!).parameters["state"]
				state.shouldNotBeNull()

				val database = connectSessionsDb(tempDb)
				listOf("pkce_verifiers", "login_requests").forEach { table ->
					withClue(table) {
						val expiresAt = transaction(database) {
							exec("SELECT expires_at_epoch_seconds FROM $table WHERE state = '$state'") { rows ->
								if (rows.next()) rows.getLong(1) else null
							}
						}
						expiresAt.shouldNotBeNull()
						expiresAt shouldBeInRange (before + LOGIN_FLOW_TTL).epochSeconds..(after + LOGIN_FLOW_TTL).epochSeconds
					}
				}
			}
		}
	}

	test("/auth/exchange rejects a malformed body with MISSING_HANDOFF_CODE") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(handoffAuthConfig(listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
					)
				}
				val response = client.post("/auth/exchange") {
					contentType(ContentType.Application.Json)
					setBody("""{"code":"","codeVerifier":""}""")
				}
				response.status shouldBe HttpStatusCode.BadRequest
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "MISSING_HANDOFF_CODE"
			}
		}
	}

	test("/auth/exchange rejects an unknown hand-off code with INVALID_HANDOFF_CODE") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(handoffAuthConfig(listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
					)
				}
				val response = client.post("/auth/exchange") {
					contentType(ContentType.Application.Json)
					setBody("""{"code":"never-issued","codeVerifier":"whatever"}""")
				}
				response.status shouldBe HttpStatusCode.Unauthorized
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "INVALID_HANDOFF_CODE"
			}
		}
	}

	test("/auth/exchange redeems a valid code for a session and sets the refresh cookie") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application {
					module(
						authTestConfig(handoffAuthConfig(listOf("https://app.example.com/"))),
						authTestSecrets(mapOf("github" to githubClientSecret)),
					)
				}

				val verifier = "handoff-verifier-string-kept-by-the-client"
				val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
					MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
				)
				val database = connectSessionsDb(tempDb)
				val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
				val handoffStore = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }
				val principal = AuthenticatedPrincipal(
					userId = "u-handoff",
					email = "handoff@example.com",
					displayName = "Hand Off",
					providerName = "github",
					authTime = Clock.System.now(),
				)
				val code = runBlocking { handoffStore.issue(principal, challenge, 30.seconds) }

				val response = client.post("/auth/exchange") {
					contentType(ContentType.Application.Json)
					setBody("""{"code":"$code","codeVerifier":"$verifier"}""")
				}
				response.status shouldBe HttpStatusCode.OK
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["token"]?.jsonPrimitive?.content.shouldNotBeBlank()
				body["refreshToken"]?.jsonPrimitive?.content.shouldNotBeBlank()

				val setCookie = response.headers["Set-Cookie"]
				setCookie.shouldNotBeNull()
				setCookie shouldContain "omnisign_refresh="
				setCookie shouldContain "HttpOnly"
				setCookie shouldContain "SameSite=Lax"
			}
		}
	}

	test("POST /auth/refresh takes the token from the cookie when the body omits it and sets the rotated one") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val principal = AuthenticatedPrincipal(
					userId = "u-cookie",
					email = "cookie@example.com",
					displayName = null,
					providerName = "test",
					authTime = Clock.System.now(),
				)
				val refresh = runBlocking { store.issue(principal, 1.days) }

				val response = client.post("/auth/refresh") {
					header(HttpHeaders.Cookie, "omnisign_refresh=${refresh.token}")
				}
				response.status shouldBe HttpStatusCode.OK
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				val rotated = body["refreshToken"]?.jsonPrimitive?.content
				rotated.shouldNotBeBlank()
				rotated shouldNotBe refresh.token
				val cookie = response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
					.single { it.startsWith("$REFRESH_TOKEN_COOKIE=") }
				cookie shouldStartWith "$REFRESH_TOKEN_COOKIE=$rotated;"
			}
		}
	}

	test("POST /auth/logout clears the refresh cookie") {
		withTempSessionsDb {
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }
				val response = client.post("/auth/logout")
				response.status shouldBe HttpStatusCode.NoContent
				val setCookie = response.headers["Set-Cookie"]
				setCookie.shouldNotBeNull()
				setCookie shouldContain "omnisign_refresh="
				setCookie shouldContain "Max-Age=0"
			}
		}
	}

	test("without sign-in, no /auth route opens the sessions database, and a sign-out still clears the cookie") {
		listOf(null, authConfig.copy(enabled = false)).forEach { auth ->
			withClue("auth block: ${auth != null}") {
				withTempSessionsDb { tempDb ->
					testApplication {
						application { module(authTestConfig(auth), authTestSecrets().copy(jwtSecret = null)) }
						suspend fun send(path: String, body: String) = client.post(path) {
							contentType(ContentType.Application.Json)
							setBody(body)
						}

						val logout = send("/auth/logout", """{"refreshToken":"a-refresh-token"}""")

						logout.status shouldBe HttpStatusCode.NoContent
						logout.headers[HttpHeaders.SetCookie].shouldNotBeNull().run {
							this shouldContain "omnisign_refresh="
							this shouldContain "Max-Age=0"
						}
						listOf(
							client.get("/auth/login"),
							send("/auth/refresh", """{"refreshToken":"a-refresh-token"}"""),
							send("/auth/exchange", """{"code":"a-code","codeVerifier":"a-verifier"}"""),
						).forEach { it.status shouldBe HttpStatusCode.ServiceUnavailable }
					}

					tempDb.exists() shouldBe false
				}
			}
		}
	}

	test("POST /auth/logout counts against the api rate-limit zone, so a spent auth zone does not block it") {
		withTempSessionsDb {
			testApplication {
				val limits = RateLimitConfig(
					auth = RateLimitConfig.Zone(limit = 1, refillPeriodSeconds = 3600),
					api = RateLimitConfig.Zone(limit = 2, refillPeriodSeconds = 3600),
				)
				application { module(authTestConfig(authConfig).copy(rateLimiting = limits), authTestSecrets()) }

				client.post("/auth/refresh").status shouldBe HttpStatusCode.BadRequest
				client.post("/auth/refresh").status shouldBe HttpStatusCode.TooManyRequests

				client.post("/auth/logout").status shouldBe HttpStatusCode.NoContent
				client.post("/auth/logout").status shouldBe HttpStatusCode.NoContent
				client.post("/auth/logout").status shouldBe HttpStatusCode.TooManyRequests
			}
		}
	}

	test("POST /auth/refresh leaves the cookie alone when the invalid token came from it") {
		withTempSessionsDb {
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }
				val response = client.post("/auth/refresh") {
					header(HttpHeaders.Cookie, "omnisign_refresh=stale-rotated-or-unknown-token")
				}
				response.status shouldBe HttpStatusCode.Unauthorized
				val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
				body["error"]?.jsonPrimitive?.content shouldBe "INVALID_REFRESH_TOKEN"
				response.headers["Set-Cookie"].shouldBeNull()
			}
		}
	}

	test("POST /auth/refresh takes the body's token before the cookie's, and keeps the cookie when it is invalid") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application { module(authTestConfig(authConfig), authTestSecrets()) }

				val store = testRefreshTokenStore(tempDb)
				val principal = AuthenticatedPrincipal(
					userId = "u-body-wins",
					email = "bodywins@example.com",
					displayName = null,
					providerName = "test",
					authTime = Clock.System.now(),
				)
				val valid = runBlocking { store.issue(principal, 1.days) }

				val rejected = client.post("/auth/refresh") {
					header(HttpHeaders.Cookie, "omnisign_refresh=${valid.token}")
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"garbage-body-token"}""")
				}
				rejected.status shouldBe HttpStatusCode.Unauthorized
				rejected.headers["Set-Cookie"].shouldBeNull()

				val accepted = client.post("/auth/refresh") {
					header(HttpHeaders.Cookie, "omnisign_refresh=${valid.token}")
				}
				accepted.status shouldBe HttpStatusCode.OK
			}
		}
	}

	test("with auth.enabled false, the providers are left alone, sign-in answers 503 or 404, and the API is open") {
		withTempSessionsDb {
			val requestedUrls = mutableListOf<String>()
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("*")).copy(enabled = false)),
						authTestSecrets().copy(jwtSecret = null),
						MockEngine { request ->
							requestedUrls += request.url.toString()
							respond("unexpected IdP request", HttpStatusCode.InternalServerError)
						},
					)
				}

				val login = client.get("/auth/login")
				login.status shouldBe HttpStatusCode.ServiceUnavailable
				Json.parseToJsonElement(login.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldBe
					"AUTH_NOT_CONFIGURED"
				client.get("/auth/redirect/idp").status shouldBe HttpStatusCode.NotFound
				client.get("/auth/callback/idp?code=idp-code&state=any-state").status shouldBe
					HttpStatusCode.NotFound
				client.post("/api/v1/validate").status shouldNotBe HttpStatusCode.Unauthorized
				requestedUrls.shouldBeEmpty()
			}
		}
	}

	test("with auth.enabled false, /auth/refresh and /auth/exchange answer 503 and spend no token or code") {
		withTempSessionsDb { tempDb ->
			testApplication {
				application {
					module(
						authTestConfig(callbackAuthConfig().copy(enabled = false)),
						authTestSecrets().copy(jwtSecret = null),
					)
				}

				val database = connectSessionsDb(tempDb)
				val refreshStore = ExposedRefreshTokenStore(database).also { it.initSchema() }
				val handoffStore = ExposedHandoffCodeStore(
					database,
					PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() }),
				).also { it.initSchema() }
				val principal = AuthenticatedPrincipal(
					userId = "u-off",
					email = "off@example.com",
					displayName = "Auth Off",
					providerName = "github",
					authTime = Clock.System.now(),
				)
				val refresh = runBlocking { refreshStore.issue(principal, 1.days) }
				val verifier = "handoff-verifier-string-kept-by-the-client"
				val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
					MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
				)
				val code = runBlocking { handoffStore.issue(principal, challenge, 30.seconds) }

				val refreshed = client.post("/auth/refresh") {
					contentType(ContentType.Application.Json)
					setBody("""{"refreshToken":"${refresh.token}"}""")
				}
				val exchanged = client.post("/auth/exchange") {
					contentType(ContentType.Application.Json)
					setBody("""{"code":"$code","codeVerifier":"$verifier"}""")
				}

				for (response in listOf(refreshed, exchanged)) {
					response.status shouldBe HttpStatusCode.ServiceUnavailable
					Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldBe
						"AUTH_NOT_CONFIGURED"
				}
				runBlocking { refreshStore.rotate(refresh.token) { 1.days } }.shouldNotBeNull()
				runBlocking { handoffStore.consume(code, verifier) }.shouldNotBeNull()
			}
		}
	}

	test("with auth.enabled false, startup names the providers listed as not set up, and is silent without any") {
		withTempSessionsDb {
			val appender = ListAppender<ILoggingEvent>().apply { start() }
			val server = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
			server.addAppender(appender)
			try {
				for (disabled in listOf(authConfig, idpAuthConfig(listOf("*"))).map { it.copy(enabled = false) }) {
					testApplication {
						application { module(authTestConfig(disabled), authTestSecrets().copy(jwtSecret = null)) }
						startApplication()
					}
				}
			} finally {
				server.detachAppender(appender)
			}

			appender.list.map { it.formattedMessage }.filter { "auth.enabled: false" in it } shouldBe
				listOf("Authentication DISABLED (auth.enabled: false) — providers listed but not set up: idp")
		}
	}

	test("GET /auth/login lists the providers of an enabled block, each with its redirect path") {
		withTempSessionsDb {
			testApplication {
				application {
					module(
						authTestConfig(idpAuthConfig(listOf("*"))),
						authTestSecrets(idpSecrets),
						oidcIdpMockEngine("{}"),
					)
				}

				val login = client.get("/auth/login")

				login.status shouldBe HttpStatusCode.OK
				val provider = Json.parseToJsonElement(login.bodyAsText()).jsonObject["providers"]
					?.jsonArray?.single()?.jsonObject.shouldNotBeNull()
				provider["name"]?.jsonPrimitive?.content shouldBe "idp"
				provider["loginUrl"]?.jsonPrimitive?.content shouldBe "/auth/redirect/idp"
			}
		}
	}

	test("the session-store prune starts only while authentication is on") {
		withTempSessionsDb {
			testApplication {
				application {
					module(authTestConfig(authConfig), authTestSecrets())
					launchSessionStorePruneIfNeeded(null).shouldBeNull()
					launchSessionStorePruneIfNeeded(idpAuthConfig(listOf("*")).copy(enabled = false)).shouldBeNull()
					runBlocking { launchSessionStorePruneIfNeeded(authConfig).shouldNotBeNull().cancelAndJoin() }
				}
				startApplication()
			}
		}
	}

	/** The issuer of Sign in with Apple's id_tokens. */
	val appleIssuer = "https://appleid.apple.com"

	/**
	 * A server configuration with one Sign in with Apple provider, for the client the test IdP
	 * signs for, whose CORS settings allow only the web client's origin, as a deployment's would.
	 */
	fun appleServerConfig(requiredClaims: Map<String, List<String>>? = null) = authTestConfig(
		authConfig.copy(
			providers = listOf(
				OidcProviderConfig(
					name = "apple",
					preset = SsoProviderPreset.APPLE,
					clientId = "test-client-id",
					allowedEmailDomains = listOf("contoso.com"),
					scopes = listOf("openid", "email"),
					requiredClaims = requiredClaims,
				),
			),
			oauthStateSecret = oauthStateSecret,
		),
	).copy(cors = CorsConfig(allowedOrigins = listOf("https://app.example")))

	/**
	 * Stand in for Sign in with Apple: its discovery document names no UserInfo endpoint, and the
	 * token exchange returns an id_token for `alice@contoso.com` with [claims] added.
	 */
	fun appleMockEngine(jwksUri: String, claims: Map<String, Any> = emptyMap()) = oidcIdpMockEngine(
		userInfoJson = "{}",
		idToken = signTestIdToken(
			appleIssuer,
			mapOf("email" to "alice@contoso.com", "email_verified" to "true") + claims,
		),
		discoveryUrl = SsoProviderPreset.APPLE.discoveryUrl!!,
		issuer = appleIssuer,
		jwksUri = jwksUri,
		declaresUserInfo = false,
	)

	/**
	 * Sign in through the Apple provider as a browser does: start at `/auth/redirect`, come back
	 * with the form `POST` Apple's page sends from its own site, carrying an id_token and a name
	 * nobody signed, and follow the server's `303` to the callback, with the login cookie.
	 *
	 * @return The authorize URL the login was sent to, and the callback's response.
	 */
	suspend fun ApplicationTestBuilder.appleLogin(): Pair<Url, HttpResponse> {
		val browser = browser()
		val authorize = Url(browser.get("/auth/redirect/apple").headers[HttpHeaders.Location].shouldNotBeNull())
		val state = authorize.parameters["state"].shouldNotBeNull()
		val formPost = browser.post("/auth/callback/apple") {
			header(HttpHeaders.Origin, "https://appleid.apple.com")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(
				listOf(
					"code" to "authorization-code-from-idp",
					"state" to state,
					"id_token" to "not-the-verified-one",
					"user" to """{"name":{"firstName":"Mallory"}}""",
				).formUrlEncode(),
			)
		}
		formPost.status shouldBe HttpStatusCode.SeeOther
		val callback = Url(formPost.headers[HttpHeaders.Location].shouldNotBeNull())
		callback.parameters.names() shouldBe setOf("code", "state")
		return authorize to browser.get(callback.encodedPathAndQuery)
	}

	test("Sign in with Apple returns by form post past CORS and signs the user in by the verified id_token") {
		withTempSessionsDb {
			withJwksServer { jwksUri ->
				testApplication {
					application {
						module(
							appleServerConfig(),
							authTestSecrets(mapOf("apple" to "apple-client-secret-jwt".sensitive())),
							appleMockEngine(jwksUri),
						)
					}

					val (authorize, callback) = appleLogin()

					authorize.parameters["response_mode"] shouldBe "form_post"
					authorize.parameters["scope"] shouldBe "openid email"
					callback.status shouldBe HttpStatusCode.OK
					val user = Json.parseToJsonElement(callback.bodyAsText()).jsonObject["user"]?.jsonObject
					user.shouldNotBeNull()
					user["userId"]?.jsonPrimitive?.content shouldBe "u1"
					user["email"]?.jsonPrimitive?.content shouldBe "alice@contoso.com"
					user["displayName"]?.jsonPrimitive?.contentOrNull.shouldBeNull()
				}
			}
		}
	}

	test("Sign in with Apple's requiredClaims are judged on the claims of the verified id_token") {
		for ((isPrivateEmail, status) in listOf("false" to HttpStatusCode.OK, "true" to HttpStatusCode.Forbidden)) {
			withTempSessionsDb {
				withJwksServer { jwksUri ->
					testApplication {
						application {
							module(
								appleServerConfig(requiredClaims = mapOf("is_private_email" to listOf("false"))),
								authTestSecrets(mapOf("apple" to "apple-client-secret-jwt".sensitive())),
								appleMockEngine(jwksUri, mapOf("is_private_email" to isPrivateEmail)),
							)
						}

						val callback = appleLogin().second

						withClue("is_private_email = $isPrivateEmail") {
							callback.status shouldBe status
							if (status == HttpStatusCode.Forbidden) callback.errorCode() shouldBe "CLAIMS_NOT_SATISFIED"
						}
					}
				}
			}
		}
	}

	test("server refuses to start a provider without a UserInfo endpoint whose id_token it would not verify") {
		withTempSessionsDb {
			val ex = shouldThrow<IllegalArgumentException> {
				testApplication {
					application {
						module(
							authTestConfig(idpAuthConfig(listOf("contoso.com"), verifyIdToken = false)),
							authTestSecrets(idpSecrets),
							oidcIdpMockEngine("{}", declaresUserInfo = false),
						)
					}
					startApplication()
				}
			}
			ex.message!! shouldContain "'idp'"
			ex.message!! shouldContain "verifyIdToken: false"
		}
	}
})




