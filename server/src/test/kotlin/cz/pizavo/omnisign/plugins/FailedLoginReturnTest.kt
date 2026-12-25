package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.auth.LoginRequest
import cz.pizavo.omnisign.auth.LoginRequestStore
import cz.pizavo.omnisign.auth.acceptLoginState
import cz.pizavo.omnisign.auth.takeLoginRequest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

/**
 * Verifies what [failedLoginReturn] does with a callback that fails with an exception: it returns the browser of a
 * login that is to return to an app and logs the exception once, and leaves every other case to the server's own
 * answer.
 *
 * The callback is a route of the test's own, over a store that knows one login.
 */
class FailedLoginReturnTest : FunSpec({

	val app = "https://app.example.com/"
	val fault = IllegalStateException("the database is gone")
	val store = mockk<LoginRequestStore>()
	val logged = ListAppender<ILoggingEvent>()
	val server = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
	var escaped: Throwable? = null

	beforeTest {
		clearMocks(store)
		coEvery { store.consume("state") } returns LoginRequest(app, "challenge") andThen null
		escaped = null
		logged.list.clear()
		logged.start()
		server.addAppender(logged)
	}

	afterTest { server.detachAppender(logged) }

	/** Call a callback that runs [handler] and keep the exception that gets past the plugin in `escaped`. */
	fun callBack(
		allowedRedirectUris: List<String> = listOf(app),
		handler: suspend ApplicationCall.() -> Unit,
		check: suspend (HttpResponse) -> Unit,
	) = testApplication {
		application {
			configureSerialization()
			configureStatusPages()
			intercept(ApplicationCallPipeline.Plugins) {
				try {
					proceed()
				} catch (e: Throwable) {
					escaped = e
					throw e
				}
			}
			routing {
				route("/callback") {
					install(failedLoginReturn("idp", allowedRedirectUris) { takeLoginRequest(store) })
					get { call.handler() }
				}
			}
		}
		check(createClient { followRedirects = false }.get("/callback"))
	}

	/** The events at [Level.ERROR] that carry an exception. */
	fun failuresLogged(): List<ILoggingEvent> =
		logged.list.filter { it.level == Level.ERROR && it.throwableProxy != null }

	test("returns the browser to the app that started the login and logs the exception once") {
		callBack(handler = { acceptLoginState("state"); throw fault }) { response ->
			response.status shouldBe HttpStatusCode.Found
			response.headers[HttpHeaders.Location] shouldBe "$app?error=OAUTH_FAILED"
		}

		escaped.shouldBeNull()
		failuresLogged().single().run {
			formattedMessage shouldBe "A login through provider 'idp' failed on an unexpected error"
			throwableProxy.message shouldBe "the database is gone"
		}
	}

	test("still knows the app after the callback has taken its request out of the store") {
		callBack(handler = { acceptLoginState("state"); takeLoginRequest(store); throw fault }) { response ->
			response.headers[HttpHeaders.Location] shouldBe "$app?error=OAUTH_FAILED"
		}
	}

	test("leaves a login it cannot return to the server's own answer, which logs the exception once") {
		coEvery { store.consume("without a hand-off") } returns null
		val handlers = listOf<Pair<List<String>, suspend ApplicationCall.() -> Unit>>(
			listOf(app) to { throw fault },
			listOf(app) to { acceptLoginState("without a hand-off"); throw fault },
			listOf("https://other.example.com/") to { acceptLoginState("state"); throw fault },
		)
		handlers.forEach { (allowed, handler) ->
			logged.list.clear()
			callBack(allowed, handler) { response ->
				response.status shouldBe HttpStatusCode.InternalServerError
				response.headers[HttpHeaders.Location].shouldBeNull()
				response.bodyAsText() shouldContain "INTERNAL_ERROR"
			}
			failuresLogged().single().throwableProxy.message shouldBe "the database is gone"
		}
	}

	test("reports the exception that ended the callback when the store fails as well") {
		coEvery { store.consume("state") } throws IllegalStateException("the store is gone, too")

		callBack(handler = { acceptLoginState("state"); throw fault }) { response ->
			response.status shouldBe HttpStatusCode.InternalServerError
		}

		failuresLogged().single().throwableProxy.message shouldBe "the database is gone"
	}

	test("lets a cancelled call stay cancelled") {
		val cancellation = CancellationException("the browser went away")

		callBack(handler = { acceptLoginState("state"); throw cancellation }) { response ->
			response.headers[HttpHeaders.Location].shouldBeNull()
		}

		escaped.shouldBeInstanceOf<CancellationException>().message shouldBe "the browser went away"
		coVerify(exactly = 0) { store.consume(any()) }
	}

	test("lets a call stay cancelled that is cancelled while the store is asked") {
		val cancellation = CancellationException("the browser went away")
		coEvery { store.consume("state") } throws cancellation

		callBack(handler = { acceptLoginState("state"); throw fault }) { response ->
			response.headers[HttpHeaders.Location].shouldBeNull()
		}

		escaped.shouldBeInstanceOf<CancellationException>().message shouldBe "the browser went away"
	}

	test("does not send a browser away whose call has been answered") {
		callBack(handler = { acceptLoginState("state"); respondText("signed in"); throw fault }) { response ->
			response.headers[HttpHeaders.Location].shouldBeNull()
		}

		escaped?.message shouldBe "the database is gone"
		coVerify(exactly = 0) { store.consume(any()) }
	}
})
