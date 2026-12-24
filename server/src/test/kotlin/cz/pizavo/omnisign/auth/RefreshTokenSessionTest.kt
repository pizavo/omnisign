package cz.pizavo.omnisign.auth

import com.auth0.jwt.JWT
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests for how the refresh tokens of one login live and die: how long the server's
 * routes let them last, and the access tokens issued with them, what ends the whole login, and what
 * the first start over the `sessions.db` of server 2.1.0 leaves of the sessions in it.
 *
 * Each test runs the server in a [testApplication] over a sessions database in a temporary file,
 * which the test opens too, to issue the tokens it starts from and to look at what is stored.
 */
class RefreshTokenSessionTest : FunSpec({

	val secrets = ServerSecrets(
		jwtSecret = "test-jwt-secret-padded-to-at-least-64-bytes-for-hs512-compatibility!!".sensitive(),
		tlsKeystorePassword = null,
		tlsPrivateKeyPassword = null,
		signingKeystorePassword = null,
		oidcClientSecrets = emptyMap(),
	)

	val alice = AuthenticatedPrincipal(
		userId = "alice-id",
		email = "alice@example.com",
		displayName = "Alice",
		providerName = "test",
		authTime = Clock.System.now() - 30.minutes,
	)

	/**
	 * Run [block] against the server with [session] as its `auth.session`, handing it the sessions
	 * database, which [prepare] has filled before the server starts.
	 */
	fun withServer(
		session: SessionConfig = SessionConfig(),
		prepare: (Database) -> Unit = {},
		block: suspend ApplicationTestBuilder.(Database) -> Unit,
	) {
		val dbFile = File.createTempFile("refresh-session-test-", ".db").also { it.delete() }
		val database = connectSessionsDb(dbFile)
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
		try {
			prepare(database)
			testApplication {
				application {
					module(
						ServerConfig(
							listen = ListenConfig(host = "127.0.0.1"),
							auth = AuthConfig(enabled = true, providers = emptyList(), session = session),
							operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
							cors = CorsConfig(allowedOrigins = listOf("*")),
						),
						secrets,
					)
				}
				block(database)
			}
		} finally {
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Post to `/auth/refresh` with [token] in the body and [cookie] in the refresh cookie, each if given. */
	suspend fun ApplicationTestBuilder.refresh(token: String? = null, cookie: String? = null): HttpResponse =
		client.post("/auth/refresh") {
			cookie?.let { header(HttpHeaders.Cookie, "$REFRESH_TOKEN_COOKIE=$it") }
			token?.let {
				contentType(ContentType.Application.Json)
				setBody("""{"refreshToken":"$it"}""")
			}
		}

	/** The member [name] of a JSON answer. */
	suspend fun HttpResponse.member(name: String): String? =
		Json.parseToJsonElement(bodyAsText()).jsonObject[name]?.jsonPrimitive?.content

	/** Refresh with [token] and return the token that replaces it. */
	suspend fun ApplicationTestBuilder.successorOf(token: String): String {
		val response = refresh(token)
		response.status shouldBe HttpStatusCode.OK
		return response.member("refreshToken").shouldNotBeNull()
	}

	/** Check that [response] is the one answer every refused refresh token gets. */
	suspend fun shouldBeRefused(response: HttpResponse) {
		response.status shouldBe HttpStatusCode.Unauthorized
		response.member("error") shouldBe "INVALID_REFRESH_TOKEN"
		response.member("message") shouldBe "Refresh token is unknown, expired, or has already been used. " +
			"Re-authenticate via the identity provider."
	}

	/** The epoch second at which the stored row of [token] expires, or `null` when there is no such row. */
	fun Database.expiryOf(token: String): Long? =
		transaction(this) {
			val hash = ExposedRefreshTokenStore.hashToken(token)
			exec("SELECT expires_at_epoch_seconds FROM refresh_token_hashes WHERE token_hash = '$hash'") { rows ->
				if (rows.next()) rows.getLong(1) else null
			}
		}

	/**
	 * Have the database hold a hand-off code of [user] and redeem it, as the web app does when the browser comes back
	 * from the sign-in.
	 */
	suspend fun ApplicationTestBuilder.redeemHandoffCode(
		database: Database,
		user: AuthenticatedPrincipal,
	): HttpResponse {
		val verifier = "handoff-verifier-string-kept-by-the-client"
		val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
			MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
		)
		val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
		val handoffCodes = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }
		val code = handoffCodes.issue(user, challenge, 30.seconds)
		return client.post("/auth/exchange") {
			contentType(ContentType.Application.Json)
			setBody("""{"code":"$code","codeVerifier":"$verifier"}""")
		}
	}

	/** How many refresh tokens, used or not, the database holds. */
	fun Database.tokenCount(): Int = transaction(this) {
		exec("SELECT COUNT(*) FROM refresh_token_hashes") { rows ->
			rows.next()
			rows.getInt(1)
		}.shouldNotBeNull()
	}

	/** Make [token] look used a minute earlier than it was. */
	fun Database.ageUseOf(token: String) {
		transaction(this) {
			val hash = ExposedRefreshTokenStore.hashToken(token)
			exec(
				"UPDATE refresh_token_hashes SET used_at_epoch_seconds = used_at_epoch_seconds - 60 " +
					"WHERE token_hash = '$hash'",
			)
		}
	}

	test("a refreshed token expires with the session, however long its configured lifetime is") {
		withServer(SessionConfig(refreshTokenLifetimeSeconds = 2_592_000, maxSessionSeconds = 28_800)) { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val issued = store.issue(alice, 1.days)

			val response = refresh(issued.token)

			response.status shouldBe HttpStatusCode.OK
			val sessionEnd = SessionConfig().sessionEnd(alice.authTime).epochSeconds
			database.expiryOf(response.member("refreshToken").shouldNotBeNull()) shouldBe sessionEnd
		}
	}

	test("an access token refreshed shortly before the end of the session lasts until then, and the answer says so") {
		val session = SessionConfig()
		val signedIn = alice.copy(authTime = Clock.System.now() - session.maxSessionSeconds.seconds + 60.seconds)
		withServer(session) { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }

			val response = refresh(store.issue(signedIn, 1.days).token)

			response.status shouldBe HttpStatusCode.OK
			val access = JWT.decode(response.member("token").shouldNotBeNull())
			access.expiresAt.time / 1000 shouldBe session.sessionEnd(signedIn.authTime).epochSeconds
			response.member("expiresIn") shouldBe ((access.expiresAt.time - access.issuedAt.time) / 1000).toString()
			client.get("/auth/session") { bearerAuth(access.token) }.status shouldBe HttpStatusCode.OK
		}
	}

	test("a server restarted with a lower maxSessionSeconds refuses the access token of a session past it at once") {
		val issued = JwtSessionService(SessionConfig(), secrets.jwtSecret).issue(alice).shouldNotBeNull()
		val expected = mapOf(
			1_860L to HttpStatusCode.OK,
			1_740L to HttpStatusCode.Unauthorized,
		)
		expected.forEach { (maxSessionSeconds, status) ->
			withServer(SessionConfig(maxSessionSeconds = maxSessionSeconds)) { database ->
				val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
				val refreshToken = store.issue(alice, 1.days).token

				withClue("maxSessionSeconds: $maxSessionSeconds") {
					client.get("/auth/session") { bearerAuth(issued.token) }.status shouldBe status
					refresh(refreshToken).status shouldBe status
				}
			}
		}
	}

	test("a refreshed token expires after its configured lifetime when the session lasts longer") {
		withServer(SessionConfig(refreshTokenLifetimeSeconds = 600, maxSessionSeconds = 28_800)) { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val issued = store.issue(alice, 1.days)

			val before = Clock.System.now().epochSeconds
			val response = refresh(issued.token)
			val after = Clock.System.now().epochSeconds

			response.status shouldBe HttpStatusCode.OK
			database.expiryOf(response.member("refreshToken").shouldNotBeNull()).shouldNotBeNull()
				.shouldBeInRange(before + 600..after + 600)
		}
	}

	test("the first token of a login, from the hand-off code, expires with the session too") {
		withServer { database ->
			val response = redeemHandoffCode(database, alice)

			response.status shouldBe HttpStatusCode.OK
			val sessionEnd = SessionConfig().sessionEnd(alice.authTime).epochSeconds
			database.expiryOf(response.member("refreshToken").shouldNotBeNull()) shouldBe sessionEnd
		}
	}

	test("a hand-off code redeemed after the end of its session signs nobody in and leaves no token behind") {
		withServer(SessionConfig(maxSessionSeconds = 600)) { database ->
			ExposedRefreshTokenStore(database).initSchema()

			val response = redeemHandoffCode(database, alice)

			response.status shouldBe HttpStatusCode.Unauthorized
			response.member("error") shouldBe "SESSION_EXPIRED"
			response.member("token").shouldBeNull()
			response.headers[HttpHeaders.SetCookie].shouldBeNull()
			database.tokenCount() shouldBe 0
		}
	}

	test("the token of a session that is over ends its login, and the answer says why and clears the cookie") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val outlivesItsSession = store.issue(alice.copy(authTime = Clock.System.now() - 1.days), 1.days).token

			val response = refresh(cookie = outlivesItsSession)

			response.status shouldBe HttpStatusCode.Unauthorized
			response.member("error") shouldBe "SESSION_EXPIRED"
			response.headers[HttpHeaders.SetCookie].shouldNotBeNull() shouldContain "$REFRESH_TOKEN_COOKIE=; Max-Age=0"
			database.tokenCount() shouldBe 0
		}
	}

	test("the end of a session whose token came in the body leaves the cookie alone, which may be another login's") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val outlivesItsSession = store.issue(alice.copy(authTime = Clock.System.now() - 1.days), 1.days).token
			val ofOtherLogin = store.issue(alice.copy(userId = "bob-id"), 1.days).token

			val response = refresh(outlivesItsSession, cookie = ofOtherLogin)

			response.member("error") shouldBe "SESSION_EXPIRED"
			response.headers[HttpHeaders.SetCookie].shouldBeNull()
			refresh(cookie = ofOtherLogin).status shouldBe HttpStatusCode.OK
		}
	}

	test("a used token in the body is only refused while the cookie holds the valid one of its login") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)
			database.ageUseOf(used)

			val refused = refresh(used, cookie = current)

			shouldBeRefused(refused)
			refused.headers[HttpHeaders.SetCookie].shouldBeNull()
			database.tokenCount() shouldBe 2
			refresh(cookie = current).status shouldBe HttpStatusCode.OK
		}
	}

	test("a used token in the body ends its login when there is no cookie") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)
			database.ageUseOf(used)

			shouldBeRefused(refresh(used))

			database.tokenCount() shouldBe 0
			shouldBeRefused(refresh(current))
		}
	}

	test("a used token in the body ends its login when the cookie's token has been used, too") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val first = store.issue(alice, 1.days).token
			val second = successorOf(first)
			val third = successorOf(second)
			listOf(first, second).forEach { database.ageUseOf(it) }

			shouldBeRefused(refresh(first, cookie = second))

			database.tokenCount() shouldBe 0
			shouldBeRefused(refresh(third))
		}
	}

	test("a used token in the body is only refused when another tab has used the cookie's token just before") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val first = store.issue(alice, 1.days).token
			val second = successorOf(first)
			database.ageUseOf(first)
			val third = successorOf(second)

			shouldBeRefused(refresh(first, cookie = second))

			database.tokenCount() shouldBe 3
			refresh(third).status shouldBe HttpStatusCode.OK
		}
	}

	test("a used token in the body ends only its own login when the cookie holds another user's token") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)
			val bobs = store.issue(alice.copy(userId = "bob-id"), 1.days).token
			database.ageUseOf(used)

			shouldBeRefused(refresh(used, cookie = bobs))

			database.tokenCount() shouldBe 1
			shouldBeRefused(refresh(current))
			refresh(cookie = bobs).status shouldBe HttpStatusCode.OK
		}
	}

	test("a used token in the body ends only its own login when the cookie holds the same user's other one") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)
			val otherLogin = store.issue(alice, 1.days).token
			database.ageUseOf(used)

			shouldBeRefused(refresh(used, cookie = otherLogin))

			database.tokenCount() shouldBe 1
			shouldBeRefused(refresh(current))
			refresh(cookie = otherLogin).status shouldBe HttpStatusCode.OK
		}
	}

	test("a used token in the body ends its login when the cookie's token is unknown") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)
			database.ageUseOf(used)

			shouldBeRefused(refresh(used, cookie = "never-issued"))

			database.tokenCount() shouldBe 0
			shouldBeRefused(refresh(current))
		}
	}

	test("a used token in the cookie alone ends its login") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)
			database.ageUseOf(used)

			shouldBeRefused(refresh(cookie = used))

			database.tokenCount() shouldBe 0
			shouldBeRefused(refresh(current))
		}
	}

	test("a second tab that refreshes with the same cookie a moment later leaves the login alone") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val shared = store.issue(alice, 1.days).token
			val current = successorOf(shared)

			val refused = refresh(cookie = shared)

			shouldBeRefused(refused)
			refused.headers[HttpHeaders.SetCookie].shouldBeNull()
			refresh(cookie = current).status shouldBe HttpStatusCode.OK
		}
	}

	test("signing out with a used token removes the current one, too") {
		withServer { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val used = store.issue(alice, 1.days).token
			val current = successorOf(used)

			val response = client.post("/auth/logout") {
				contentType(ContentType.Application.Json)
				setBody("""{"refreshToken":"$used"}""")
			}

			response.status shouldBe HttpStatusCode.NoContent
			database.tokenCount() shouldBe 0
			shouldBeRefused(refresh(current))
		}
	}

	test("the first start over the sessions.db of server 2.1.0 keeps the sessions in it") {
		withServer(
			prepare = { database ->
				val inAMonth = (Clock.System.now() + 30.days).epochSeconds
				val yesterday = alice.copy(authTime = Clock.System.now() - 1.days)
				database.createRefreshTokensOf210()
				database.insertRefreshTokenOf210("laptop", alice, inAMonth)
				database.insertRefreshTokenOf210("phone", alice, inAMonth)
				database.insertRefreshTokenOf210("over", yesterday, inAMonth)
			},
		) { database ->
			val current = successorOf("laptop")
			database.ageUseOf("laptop")

			refresh("over").member("error") shouldBe "SESSION_EXPIRED"
			shouldBeRefused(refresh("laptop"))
			shouldBeRefused(refresh(current))
			refresh("phone").status shouldBe HttpStatusCode.OK
		}
	}
})
