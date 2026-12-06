package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.utils.io.ByteReadChannel

/**
 * Verifies that [configureFormPostCallbacks] answers the `POST` with which a provider returning by
 * `form_post` brings the browser back with a `303` to the same callback, passing on only the
 * parameters the callback reads, before CORS can refuse it, and leaves every other request to the
 * routes.
 */
class FormPostCallbackTest : FunSpec({

	val apple = OidcProviderConfig(
		name = "apple",
		preset = SsoProviderPreset.APPLE,
		clientId = "com.example.omnisign",
		allowedEmailDomains = listOf("contoso.com"),
		scopes = listOf("openid", "email"),
	)
	val google = OidcProviderConfig(
		name = "google",
		preset = SsoProviderPreset.GOOGLE,
		clientId = "google-client",
		allowedEmailDomains = listOf("contoso.com"),
	)
	val enabled = AuthConfig(enabled = true, providers = listOf(apple, google))

	/**
	 * Install the plugin for [config] at `https://omnisign.example`, behind CORS that allows only the
	 * web client's origin, beside routes that answer with their own names.
	 */
	fun Application.callbackApp(config: AuthConfig?) {
		configureSerialization()
		configureStatusPages()
		configureCors(CorsConfig(allowedOrigins = listOf("https://app.example")))
		configureFormPostCallbacks(config, "https://omnisign.example")
		routing {
			get("/auth/callback/apple") { call.respondText("apple get route") }
			post("/auth/callback/apple") { call.respondText("apple post route") }
			post("/auth/callback/google") { call.respondText("google post route") }
		}
	}

	/** Post [form] to [path] from Apple's site, as a browser does when Apple sends it back. */
	suspend fun ApplicationTestBuilder.postFromApple(path: String, form: String): HttpResponse =
		createClient { followRedirects = false }.post(path) {
			header(HttpHeaders.Origin, "https://appleid.apple.com")
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(form)
		}

	/** Post [form] to Apple's callback without declaring its length, as a chunked body. */
	suspend fun ApplicationTestBuilder.streamToApple(form: String): HttpResponse =
		createClient { followRedirects = false }.post("/auth/callback/apple") {
			contentType(ContentType.Application.FormUrlEncoded)
			setBody(ByteReadChannel(form.encodeToByteArray()))
		}

	test("a form post to Apple's callback is answered 303 to that callback with only code and state") {
		testApplication {
			application { callbackApp(enabled) }

			val response = postFromApple(
				"/auth/callback/apple",
				"code=c-1%2Bx&state=s%2F1%3D&id_token=eyJhbGciOiJSUzI1NiJ9.e30.c2ln" +
					"&user=%7B%22name%22%3A%7B%22firstName%22%3A%22Eve%22%7D%7D",
			)

			response.status shouldBe HttpStatusCode.SeeOther
			response.headers[HttpHeaders.CacheControl] shouldBe "no-store"
			val location = response.headers[HttpHeaders.Location]!!
			location.substringBefore('?') shouldBe "https://omnisign.example/auth/callback/apple"
			val parameters = Url(location).parameters
			parameters.names() shouldBe setOf("code", "state")
			parameters["code"] shouldBe "c-1+x"
			parameters["state"] shouldBe "s/1="
		}
	}

	test("an error Apple posts, such as a cancelled sign-in, is passed on with its description and state") {
		testApplication {
			application { callbackApp(enabled) }

			val response = postFromApple(
				"/auth/callback/apple",
				"error=user_cancelled_authorize&error_description=The+user+cancelled&state=s1",
			)

			response.status shouldBe HttpStatusCode.SeeOther
			val parameters = Url(response.headers[HttpHeaders.Location]!!).parameters
			parameters.names() shouldBe setOf("error", "error_description", "state")
			parameters["error"] shouldBe "user_cancelled_authorize"
			parameters["error_description"] shouldBe "The user cancelled"
			parameters["state"] shouldBe "s1"
		}
	}

	test("Apple's post gets past CORS, which still refuses a post from Apple's site to another callback") {
		testApplication {
			application { callbackApp(enabled) }

			postFromApple("/auth/callback/apple", "code=c1&state=s1").status shouldBe HttpStatusCode.SeeOther
			postFromApple("/auth/callback/google", "code=c1&state=s1").status shouldBe HttpStatusCode.Forbidden
		}
	}

	test("a get even with a form body, a post that is no form, and another callback's post are left to the routes") {
		testApplication {
			application { callbackApp(enabled) }

			client.get("/auth/callback/apple?code=c1&state=s1") {
				contentType(ContentType.Application.FormUrlEncoded)
				setBody("code=c2&state=s2")
			}.bodyAsText() shouldBe "apple get route"
			client.post("/auth/callback/apple") {
				contentType(ContentType.Application.Json)
				setBody("""{"code":"c1","state":"s1"}""")
			}.bodyAsText() shouldBe "apple post route"
			client.post("/auth/callback/google") {
				contentType(ContentType.Application.FormUrlEncoded)
				setBody("code=c1&state=s1")
			}.bodyAsText() shouldBe "google post route"
		}
	}

	test("a form of 16 KiB is read, and a longer one refused with 413, whether it declares its length or not") {
		testApplication {
			application { callbackApp(enabled) }
			val head = "code=c1&state=s1&user="
			val atLimit = head + "x".repeat(16 * 1024 - head.length)
			val overLimit = atLimit + "x"

			withClue("declared length") {
				postFromApple("/auth/callback/apple", atLimit).status shouldBe HttpStatusCode.SeeOther
				postFromApple("/auth/callback/apple", overLimit).status shouldBe HttpStatusCode.PayloadTooLarge
			}
			withClue("chunked") {
				streamToApple(atLimit).status shouldBe HttpStatusCode.SeeOther
				streamToApple(overLimit).status shouldBe HttpStatusCode.PayloadTooLarge
			}
		}
	}

	test("a form with a malformed escape is refused with 400, and the answer quotes nothing of it") {
		testApplication {
			application { callbackApp(enabled) }

			for (form in listOf("code=secret-code&state=%", "code=%zz&state=secret-state", "code=secret%E0%A4%A")) {
				val response = postFromApple("/auth/callback/apple", form)
				val body = response.bodyAsText()

				withClue(form) {
					response.status shouldBe HttpStatusCode.BadRequest
					body shouldContain "BAD_REQUEST"
					body shouldNotContain "secret"
				}
			}
		}
	}

	test("nothing is installed while authentication is off or no provider returns by form post") {
		val configs = listOf(
			null,
			enabled.copy(enabled = false),
			AuthConfig(enabled = true, providers = listOf(google)),
		)
		for (config in configs) {
			testApplication {
				application { callbackApp(config) }

				val response = client.post("/auth/callback/apple") {
					contentType(ContentType.Application.FormUrlEncoded)
					setBody("code=c1&state=s1")
				}

				withClue("$config") { response.bodyAsText() shouldBe "apple post route" }
			}
		}
	}
})
