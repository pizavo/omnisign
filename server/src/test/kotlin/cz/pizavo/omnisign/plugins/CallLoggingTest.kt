package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the access line [configureCallLogging] writes for each request: [loggedRequestUri] keeps the path and the
 * name of every query parameter, and the values of `profile`, `returnTo`, `error`, `error_description` and `error_uri`
 * alone, so that the authorization code and the `state` an identity provider sends to a callback never reach the log,
 * whether the callback is reached with a `GET`, after the `303` that answers a provider's form post, or not at all.
 */
class CallLoggingTest : FunSpec({

	test("an OIDC callback's code, state and other values are left out, and the names of its parameters kept") {
		loggedRequestUri("/auth/callback/google?code=4%2F0Aean-x&state=eyJhbGciOi.e30.c2ln&scope=openid+email") shouldBe
			"/auth/callback/google?code=***&state=***&scope=***"
	}

	test("the error an identity provider reports, its description and its page are kept, its state left out") {
		val uri = "/auth/callback/google?error=access_denied&error_description=The+user+declined" +
			"&error_uri=https%3A%2F%2Fidp.example%2Ferror&state=eyJhbGciOi.e30.c2ln"

		loggedRequestUri(uri) shouldBe "/auth/callback/google?error=access_denied&error_description=The+user+declined" +
			"&error_uri=https%3A%2F%2Fidp.example%2Ferror&state=***"
	}

	test("values are left out on every path, but those of profile and returnTo") {
		val uris = mapOf(
			"/api/v1/config/resolved?profile=qualified" to "/api/v1/config/resolved?profile=qualified",
			"/auth/redirect/google?returnTo=https%3A%2F%2Fapp.example%2F&handoffChallenge=Zk9v" to
				"/auth/redirect/google?returnTo=https%3A%2F%2Fapp.example%2F&handoffChallenge=***",
			"/omnisign/auth/callback/google?code=4%2F0Aean-x" to "/omnisign/auth/callback/google?code=***",
			"/api/v1/health?token=abc&profile=" to "/api/v1/health?token=***&profile=",
		)
		for ((uri, logged) in uris) withClue(uri) { loggedRequestUri(uri) shouldBe logged }
	}

	test("a parameter's name is compared as sent, so a percent-encoded one loses its value") {
		loggedRequestUri("/api/v1/config/resolved?%70rofile=4%2F0Aean-x") shouldBe
			"/api/v1/config/resolved?%70rofile=***"
	}

	test("a URI without a query, or with an empty one, is written as sent, and so is a parameter without a value") {
		loggedRequestUri("/api/v1/health") shouldBe "/api/v1/health"
		loggedRequestUri("/api/v1/health?") shouldBe "/api/v1/health?"
		loggedRequestUri("/auth/callback/google?flag&code=") shouldBe "/auth/callback/google?flag&code=***"
	}

	test("the access lines of a callback, by GET, after a form post's 303 or under a path prefix, keep no secret") {
		val apple = OidcProviderConfig(
			name = "apple",
			preset = SsoProviderPreset.APPLE,
			clientId = "com.example.omnisign",
			allowedEmailDomains = listOf("contoso.com"),
			scopes = listOf("openid", "email"),
		)
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
		root.addAppender(appender)
		try {
			testApplication {
				application {
					configureCallId()
					configureCallLogging()
					val auth = AuthConfig(enabled = true, providers = listOf(apple))
					configureFormPostCallbacks(auth, "https://omnisign.example")
					routing { get("/auth/callback/apple") { call.respondText("signed in") } }
				}
				val client = createClient { followRedirects = false }

				client.post("/auth/callback/apple") {
					contentType(ContentType.Application.FormUrlEncoded)
					setBody("code=SECRET-CODE&state=SECRET-STATE&id_token=SECRET-TOKEN")
				}.status shouldBe HttpStatusCode.SeeOther
				client.get("/auth/callback/apple?code=SECRET-CODE&state=SECRET-STATE").status shouldBe HttpStatusCode.OK
				client.get("/omnisign/auth/callback/apple?code=SECRET-CODE&state=SECRET-STATE").status shouldBe
					HttpStatusCode.NotFound

				val expected = listOf(
					"303 See Other | POST /auth/callback/apple | id=",
					"200 OK | GET /auth/callback/apple?code=***&state=*** | id=",
					"404 Not Found | GET /omnisign/auth/callback/apple?code=***&state=*** | id=",
				)
				eventually(5.seconds) {
					val lines = appender.list.map { it.formattedMessage }.filter { " | id=" in it }
					lines.map { it.substringBefore(" | id=") + " | id=" } shouldContainAll expected
				}
			}
		} finally {
			root.detachAppender(appender)
		}

		for (event in appender.list) event.formattedMessage shouldNotContain "SECRET-"
	}
})
