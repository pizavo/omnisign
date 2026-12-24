package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests for the refresh cookie of a server reached over TLS, here through a proxy that
 * terminates it: only the name that no other host can set counts, and the cookie that server 2.1.0
 * and older set, whose name any site under the same parent domain can use, is cleared where it
 * arrives.
 *
 * Each test runs the server in a [testApplication] over a sessions database in a temporary file,
 * which the test opens too, to issue the tokens it starts from.
 */
class SecureRefreshCookieTest : FunSpec({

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
		authTime = Clock.System.now(),
	)
	val mallory = alice.copy(userId = "mallory-id", email = "mallory@example.com", displayName = "Mallory")

	val outdatedCookieCleared = "omnisign_refresh=; Max-Age=0; Path=/auth/refresh; Secure; HttpOnly; SameSite=Lax"

	/** Run [block] against a server behind a proxy that terminates TLS, handing it the sessions database. */
	fun withServer(block: suspend ApplicationTestBuilder.(Database) -> Unit) {
		val dbFile = File.createTempFile("secure-refresh-cookie-test-", ".db").also { it.delete() }
		val database = Database.connect("jdbc:sqlite:${dbFile.absolutePath}", driver = "org.sqlite.JDBC")
		System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
		try {
			testApplication {
				application {
					module(
						ServerConfig(
							listen = ListenConfig(host = "127.0.0.1"),
							proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1")),
							auth = AuthConfig(enabled = true, providers = emptyList()),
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

	/** Issue the first refresh token of a login of [principal]. */
	suspend fun Database.signIn(principal: AuthenticatedPrincipal): String =
		ExposedRefreshTokenStore(this).also { it.initSchema() }.issue(principal, 1.days).token

	/** Post to `/auth/refresh` with [cookies] as the `Cookie` header and [token] in the body, if given. */
	suspend fun ApplicationTestBuilder.refresh(cookies: String, token: String? = null): HttpResponse =
		client.post("/auth/refresh") {
			header(HttpHeaders.Cookie, cookies)
			token?.let {
				contentType(ContentType.Application.Json)
				setBody("""{"refreshToken":"$it"}""")
			}
		}

	/** The member [name] of a JSON answer. */
	suspend fun HttpResponse.member(name: String): String? =
		Json.parseToJsonElement(bodyAsText()).jsonObject[name]?.jsonPrimitive?.content

	/** The ID of the user a [TokenResponse][cz.pizavo.omnisign.api.model.responses.TokenResponse] is for. */
	suspend fun HttpResponse.userId(): String? =
		Json.parseToJsonElement(bodyAsText()).jsonObject["user"]?.jsonObject?.get("userId")?.jsonPrimitive?.content

	/** Every `Set-Cookie` of the answer, in the order the server wrote them. */
	fun HttpResponse.setCookies(): List<String> = headers.getAll(HttpHeaders.SetCookie).orEmpty()

	/** The one `Set-Cookie` that hands the browser [token] as the refresh cookie of a server reached over TLS. */
	fun refreshCookieWith(token: String?): String =
		"__Host-omnisign_refresh=$token; Path=/; Secure; HttpOnly; SameSite=Lax"

	test("a refresh cookie of the plain name opens no session: its token stays unspent, and it is cleared") {
		withServer { database ->
			val planted = database.signIn(mallory)

			val refused = refresh("omnisign_refresh=$planted")

			refused.status shouldBe HttpStatusCode.BadRequest
			refused.member("error") shouldBe "MISSING_REFRESH_TOKEN"
			refused.member("message").shouldNotBeNull() shouldContain "the `__Host-omnisign_refresh` cookie"
			refused.setCookies() shouldContainExactly listOf(outdatedCookieCleared)
			refresh("__Host-omnisign_refresh=$planted").status shouldBe HttpStatusCode.OK
		}
	}

	test("the server's own cookie decides the session, whichever cookie comes last") {
		withServer { database ->
			val planted = "omnisign_refresh=${database.signIn(mallory)}"
			var own = database.signIn(alice)

			for (cookies in listOf<(String) -> String>({ "$it; $planted" }, { "$planted; $it" })) {
				val sent = cookies("__Host-omnisign_refresh=$own")
				withClue(sent) {
					val response = refresh(sent)

					response.status shouldBe HttpStatusCode.OK
					response.userId() shouldBe "alice-id"
					own = response.member("refreshToken").shouldNotBeNull()
					response.setCookies() shouldContainExactly
						listOf(outdatedCookieCleared, refreshCookieWith(own))
				}
			}
		}
	}

	test("a plain-named cookie cannot vouch for a used token, which ends its login as without a cookie") {
		withServer { database ->
			val used = database.signIn(alice)
			val current = refresh("other=1", token = used).member("refreshToken").shouldNotBeNull()
			transaction(database) {
				exec("UPDATE refresh_token_hashes SET used_at_epoch_seconds = used_at_epoch_seconds - 60")
			}

			refresh("omnisign_refresh=$current", token = used).status shouldBe HttpStatusCode.Unauthorized

			refresh("__Host-omnisign_refresh=$current").status shouldBe HttpStatusCode.Unauthorized
		}
	}

	test("a tab that holds its token over the update carries on, and gets the new cookie for the old one") {
		withServer { database ->
			val held = database.signIn(alice)

			val response = refresh("omnisign_refresh=$held", token = held)

			response.status shouldBe HttpStatusCode.OK
			response.setCookies() shouldContainExactly
				listOf(outdatedCookieCleared, refreshCookieWith(response.member("refreshToken")))
		}
	}

	test("a refresh cookie whose value has a malformed % is refused under the server's name alone") {
		withServer { database ->
			val own = database.signIn(alice)

			refresh("__Host-omnisign_refresh=token%zz").status shouldBe HttpStatusCode.BadRequest
			refresh("__Host-omnisign_refresh=$own; omnisign_refresh=token%zz").status shouldBe HttpStatusCode.OK
		}
	}

	test("the exchange of a hand-off code sets the cookie, on the whole host and nowhere else") {
		withServer { database ->
			val verifier = "handoff-verifier-string-kept-by-the-client"
			val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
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
			response.setCookies() shouldContainExactly listOf(refreshCookieWith(response.member("refreshToken")))
		}
	}

	test("signing out clears the cookie of the server's name") {
		withServer {
			client.post("/auth/logout").setCookies() shouldContainExactly
				listOf("__Host-omnisign_refresh=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=Lax")
		}
	}
})
