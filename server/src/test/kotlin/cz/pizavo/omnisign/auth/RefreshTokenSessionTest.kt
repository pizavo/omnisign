package cz.pizavo.omnisign.auth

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
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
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
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests for how the refresh tokens of one login live and die: how long the server's
 * routes let them last.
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

	/** Run [block] against the server with [session] as its `auth.session`, handing it the sessions database. */
	fun withServer(
		session: SessionConfig = SessionConfig(),
		block: suspend ApplicationTestBuilder.(Database) -> Unit,
	) {
		val dbFile = File.createTempFile("refresh-session-test-", ".db").also { it.delete() }
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
		try {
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
				block(Database.connect("jdbc:sqlite:${dbFile.absolutePath}", driver = "org.sqlite.JDBC"))
			}
		} finally {
			System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Post [token] to `/auth/refresh` in the body. */
	suspend fun ApplicationTestBuilder.refresh(token: String): HttpResponse =
		client.post("/auth/refresh") {
			contentType(ContentType.Application.Json)
			setBody("""{"refreshToken":"$token"}""")
		}

	/** The member [name] of a JSON answer. */
	suspend fun HttpResponse.member(name: String): String? =
		Json.parseToJsonElement(bodyAsText()).jsonObject[name]?.jsonPrimitive?.content

	/** The epoch second at which the stored row of [token] expires, or `null` when there is no such row. */
	fun Database.expiryOf(token: String): Long? =
		transaction(this) {
			val hash = ExposedRefreshTokenStore.hashToken(token)
			exec("SELECT expires_at_epoch_seconds FROM refresh_token_hashes WHERE token_hash = '$hash'") { rows ->
				if (rows.next()) rows.getLong(1) else null
			}
		}

	test("a refreshed token expires with the session, however long its configured lifetime is") {
		withServer(SessionConfig(refreshTokenLifetimeSeconds = 2_592_000, maxSessionSeconds = 28_800)) { database ->
			val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
			val issued = store.issue(alice, 1.days)

			val response = refresh(issued.token)

			response.status shouldBe HttpStatusCode.OK
			val sessionEnd = alice.authTime.epochSeconds + 28_800
			database.expiryOf(response.member("refreshToken").shouldNotBeNull()) shouldBe sessionEnd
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
			val verifier = "handoff-verifier-string-kept-by-the-client"
			val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
				MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
			)
			val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
			val handoffCodes = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }
			val code = handoffCodes.issue(alice, challenge, 30.seconds)

			val response = client.post("/auth/exchange") {
				contentType(ContentType.Application.Json)
				setBody("""{"code":"$code","codeVerifier":"$verifier"}""")
			}

			response.status shouldBe HttpStatusCode.OK
			val sessionEnd = alice.authTime.epochSeconds + SessionConfig().maxSessionSeconds
			database.expiryOf(response.member("refreshToken").shouldNotBeNull()) shouldBe sessionEnd
		}
	}
})
