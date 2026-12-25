package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.api.model.responses.ApiError
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Verifies which callbacks [loginCallbackFilter] lets through to the login they answer, and what it answers and logs
 * for the others.
 *
 * The callback is a route of the test's own, which tells that it was reached.
 */
class LoginCallbackFilterTest : FunSpec({

	val form = "application/x-www-form-urlencoded; charset=UTF-8"
	val logged = ListAppender<ILoggingEvent>()
	val omnisign = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger

	beforeTest {
		logged.list.clear()
		logged.start()
		omnisign.addAppender(logged)
	}

	afterTest { omnisign.detachAppender(logged) }

	/**
	 * Call the callback with [query] and a body of [contentType], if given, and hand the answer to [check]. When
	 * [answered] is set, a plugin around the filter has answered the call before the filter sees it.
	 */
	fun callBack(
		query: String,
		contentType: String? = null,
		answered: Boolean = false,
		check: suspend (HttpResponse) -> Unit,
	) = testApplication {
		application {
			configureSerialization()
			routing {
				route("/callback") {
					if (answered) {
						install(
							createRouteScopedPlugin("Answered") {
								onCall { it.respondText("too many", status = HttpStatusCode.TooManyRequests) }
							},
						)
					}
					install(loginCallbackFilter("idp"))
					get { call.respondText("reached") }
				}
			}
		}
		check(client.get("/callback$query") { contentType?.let { header(HttpHeaders.ContentType, it) } })
	}

	test("lets a callback through that brings a state with a code or an error") {
		listOf(
			"?code=c&state=s",
			"?state=s&error=access_denied",
			"?error=server_error&code=c&state=s&error_description=d",
			"?code=&state=",
		).forEach { query ->
			withClue(query) {
				callBack(query) { response ->
					response.status shouldBe HttpStatusCode.OK
					response.bodyAsText() shouldBe "reached"
				}
			}
		}

		logged.list.shouldBeEmpty()
	}

	test("refuses every other callback, and logs why without a word of the request") {
		listOf(
			Triple("", null, "it brings no state"),
			Triple("?code=secret-code", null, "it brings no state"),
			Triple("?error=secret-error", null, "it brings no state"),
			Triple("?state=secret-state", null, "it brings neither a code nor an error"),
			Triple("?state=secret-state&error_description=secret", null, "it brings neither a code nor an error"),
			Triple("?code=secret-code&state=secret-state", form, "it claims to carry a form"),
		).forEach { (query, contentType, reason) ->
			withClue("'$query' $contentType") {
				logged.list.clear()

				callBack(query, contentType) { response ->
					response.status shouldBe HttpStatusCode.Unauthorized
					Json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe ApiError(
						error = "OAUTH_FAILED",
						message = "This sign-in is over, or it was started in another browser or with cookies " +
							"blocked. Start a new one.",
					)
				}

				logged.list.single().run {
					level shouldBe Level.INFO
					formattedMessage shouldBe "Refused a login callback for provider 'idp': $reason"
				}
			}
		}
	}

	test("leaves a callback alone that has been answered already") {
		callBack("", answered = true) { response ->
			response.status shouldBe HttpStatusCode.TooManyRequests
			response.bodyAsText() shouldBe "too many"
		}

		logged.list.shouldBeEmpty()
	}
})
