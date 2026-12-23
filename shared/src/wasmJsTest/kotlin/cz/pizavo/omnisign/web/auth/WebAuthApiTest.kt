package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.testing.bodyText
import cz.pizavo.omnisign.testing.mockApiClient
import cz.pizavo.omnisign.testing.sessionUser
import cz.pizavo.omnisign.testing.tokenResponseJson
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.js.Promise
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [WebAuthApi] reads the `/auth` endpoints as *values* rather than exceptions — the reason
 * it runs on a bare client — and in particular that it tells a list of providers that could not be
 * read from a server without any, and the three refresh outcomes apart, since
 * conflating an unreachable server with a dead session would sign users out on a network blip. It
 * also checks that a tab whose refresh token another tab has spent carries on with the cookie's, but
 * only as the same user, that a refresh which outlives a silent server leaves nothing behind, and
 * that a sign-out waits for a refresh under way and clears the tokens only once the server has
 * confirmed it, and that the sign-in requests ask the browser to send its cookies only while the
 * server's CORS settings allow them.
 */
class WebAuthApiTest : FunSpec({

	val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

	test("lists the providers the server offers") {
		val state = WebAuthState()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				respond(
					content = """{"providers":[{"name":"corp","displayName":"Corp SSO","type":"oidc","loginUrl":"/auth/login/corp"}]}""",
					headers = jsonHeaders,
				)
			},
			state,
		)

		val providers = api.loginOptions().shouldBeRight()

		providers.map { it.name } shouldBe listOf("corp")
		providers.single().loginUrl shouldBe "/auth/login/corp"
	}

	test("lists no providers when the server says that authentication is not configured") {
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				respond(
					content = """{"error":"AUTH_NOT_CONFIGURED","message":"Authentication is not configured"}""",
					status = HttpStatusCode.ServiceUnavailable,
					headers = jsonHeaders,
				)
			},
			WebAuthState(),
		)

		api.loginOptions().shouldBeRight().shouldBeEmpty()
	}

	test("reports a refused request for the providers, and an answer that lists none, as an error") {
		val rateLimited = """{"error":"RATE_LIMITED","message":"Too many requests"}"""
		val htmlHeaders = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString())
		listOf(
			Triple(HttpStatusCode.TooManyRequests, rateLimited, jsonHeaders),
			Triple(HttpStatusCode.ServiceUnavailable, rateLimited, jsonHeaders),
			Triple(HttpStatusCode.ServiceUnavailable, "<html/>", htmlHeaders),
			Triple(HttpStatusCode.BadGateway, "<html/>", htmlHeaders),
			Triple(HttpStatusCode.OK, "<html/>", htmlHeaders),
			Triple(HttpStatusCode.OK, "<html/>", jsonHeaders),
		).forEach { (status, body, headers) ->
			withClue("$status with $body") {
				val api = WebAuthApi(
					mockApiClient(expectSuccess = false) { respond(body, status, headers) },
					WebAuthState(),
				)

				api.loginOptions().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>()
			}
		}
	}

	test("reports the providers of a server that cannot be reached, or never answers, as an error") {
		val unreachable = WebAuthApi(
			mockApiClient(expectSuccess = false) { throw RuntimeException("connection refused") },
			WebAuthState(),
		)
		val silent = WebAuthApi(
			mockApiClient(expectSuccess = false) { awaitCancellation() },
			WebAuthState(),
			requestTimeout = 5.milliseconds,
		)

		unreachable.loginOptions().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>()
		silent.loginOptions().shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>()
	}

	test("exchanges a hand-off code and its verifier for a session") {
		val state = WebAuthState()
		var method: HttpMethod? = null
		var url = ""
		var body = ""
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				method = request.method
				url = request.url.toString()
				body = request.body.bodyText()
				respond(content = tokenResponseJson("access-1", "refresh-1"), headers = jsonHeaders)
			},
			state,
		)

		api.exchange(code = "handoff-code", verifier = "pkce-verifier") shouldBe true

		method shouldBe HttpMethod.Post
		url shouldContain "auth/exchange"
		body shouldContain "handoff-code"
		body shouldContain "pkce-verifier"
		state.accessToken shouldBe "access-1"
		state.refreshToken shouldBe "refresh-1"
		state.user shouldBe sessionUser()
	}

	test("rejects an expired or mismatched hand-off code without touching the session") {
		val state = WebAuthState()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				respond(content = """{"error":"INVALID_CODE","message":"unknown"}""", status = HttpStatusCode.BadRequest, headers = jsonHeaders)
			},
			state,
		)

		api.exchange(code = "stale", verifier = "v") shouldBe false

		state.accessToken shouldBe null
	}

	test("gives up on a hand-off code the server does not answer in time, without touching the session") {
		val state = WebAuthState()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { awaitCancellation() },
			state,
			requestTimeout = 5.milliseconds,
		)

		withTimeoutOrNull(5.seconds) { api.exchange(code = "code", verifier = "v") } shouldBe false
		state.accessToken shouldBe null
	}

	test("refreshes mid-session by spending the held refresh token") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		var body = ""
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				body = request.body.bodyText()
				respond(content = tokenResponseJson("access-2", "refresh-2"), headers = jsonHeaders)
			},
			state,
		)

		api.refresh() shouldBe RefreshOutcome.Refreshed

		body shouldContain "refresh-1"
		state.accessToken shouldBe "access-2"
		state.refreshToken shouldBe "refresh-2"
	}

	test("refreshes after a reload with an empty body so the server reads its cookie") {
		val state = WebAuthState()
		var body = "unset"
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				body = request.body.bodyText()
				respond(content = tokenResponseJson("access-1", "refresh-1"), headers = jsonHeaders)
			},
			state,
		)

		api.refresh() shouldBe RefreshOutcome.Refreshed

		body shouldBe ""
		state.accessToken shouldBe "access-1"
	}

	test("reports a rejected refresh token as the end of the session") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				respond(content = "", status = HttpStatusCode.Unauthorized)
			},
			state,
		)

		api.refresh() shouldBe RefreshOutcome.SessionOver
	}

	test("reports a server error as transient so a blip is not mistaken for a sign-out") {
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				respond(content = "", status = HttpStatusCode.BadGateway)
			},
			WebAuthState(),
		)

		api.refresh() shouldBe RefreshOutcome.TransientError
	}

	test("reports an unreachable server as transient") {
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { throw RuntimeException("connection refused") },
			WebAuthState(),
		)

		api.refresh() shouldBe RefreshOutcome.TransientError
	}

	test("falls back to the cookie when another tab has spent the held refresh token") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val bodies = mutableListOf<String>()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				bodies += request.body.bodyText()
				if (bodies.size == 1) {
					respond(
						content = """{"error":"INVALID_REFRESH_TOKEN","message":"already used"}""",
						status = HttpStatusCode.Unauthorized,
						headers = jsonHeaders,
					)
				} else {
					respond(content = tokenResponseJson("access-3", "refresh-3"), headers = jsonHeaders)
				}
			},
			state,
		)

		api.refresh() shouldBe RefreshOutcome.Refreshed

		bodies.size shouldBe 2
		bodies[0] shouldContain "refresh-1"
		bodies[1] shouldBe ""
		state.accessToken shouldBe "access-3"
		state.refreshToken shouldBe "refresh-3"
	}

	test("does not carry on as another user whose session the cookie holds") {
		for (other in listOf(sessionUser(userId = "user-2"), sessionUser(providerName = "other-idp"))) {
			val state = WebAuthState()
			state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
			var requests = 0
			val api = WebAuthApi(
				mockApiClient(expectSuccess = false) {
					requests++
					if (requests == 1) {
						respond(content = "", status = HttpStatusCode.Unauthorized)
					} else {
						respond(content = tokenResponseJson("their-access", "their-refresh", other), headers = jsonHeaders)
					}
				},
				state,
			)

			withClue(other.toString()) {
				api.refresh() shouldBe RefreshOutcome.SessionOver
				requests shouldBe 2
				state.accessToken shouldBe "access-1"
				state.user shouldBe sessionUser()
			}
		}
	}

	test("reports the end of the session when the cookie offers nothing either") {
		for (cookieAnswer in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.BadRequest)) {
			val state = WebAuthState()
			state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
			var requests = 0
			val api = WebAuthApi(
				mockApiClient(expectSuccess = false) {
					requests++
					respond(content = "", status = if (requests == 1) HttpStatusCode.Unauthorized else cookieAnswer)
				},
				state,
			)

			withClue(cookieAnswer.toString()) {
				api.refresh() shouldBe RefreshOutcome.SessionOver
				requests shouldBe 2
			}
		}
	}

	test("keeps the session when the cookie fallback cannot reach the server") {
		for (unreachable in listOf(true, false)) {
			val state = WebAuthState()
			state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
			var requests = 0
			val api = WebAuthApi(
				mockApiClient(expectSuccess = false) {
					requests++
					when {
						requests == 1 -> respond(content = "", status = HttpStatusCode.Unauthorized)
						unreachable -> throw RuntimeException("connection refused")
						else -> respond(content = "", status = HttpStatusCode.BadGateway)
					}
				},
				state,
			)

			withClue(if (unreachable) "unreachable" else "502") {
				api.refresh() shouldBe RefreshOutcome.TransientError
				requests shouldBe 2
			}
		}
	}

	test("tries the cookie only after the server has refused the held token") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		var requests = 0
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				requests++
				respond(content = "", status = HttpStatusCode.BadGateway)
			},
			state,
		)

		api.refresh() shouldBe RefreshOutcome.TransientError

		requests shouldBe 1
	}

	test("reports a refresh without a body that finds no cookie as no session, and asks only once") {
		for (answer in listOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized)) {
			var requests = 0
			val api = WebAuthApi(
				mockApiClient(expectSuccess = false) {
					requests++
					respond(content = "", status = answer)
				},
				WebAuthState(),
			)

			withClue(answer.toString()) {
				api.refresh() shouldBe RefreshOutcome.SessionOver
				requests shouldBe 1
			}
		}
	}

	test("keeps the rotated pair when the caller is cancelled while the refresh is in flight") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val requestArrived = CompletableDeferred<Unit>()
		val answer = CompletableDeferred<Unit>()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				requestArrived.complete(Unit)
				answer.await()
				respond(content = tokenResponseJson("access-2", "refresh-2"), headers = jsonHeaders)
			},
			state,
		)

		coroutineScope {
			val caller = launch { api.refresh() }
			requestArrived.await()
			caller.cancel()
			answer.complete(Unit)
			caller.join()
		}

		state.accessToken shouldBe "access-2"
		state.refreshToken shouldBe "refresh-2"
	}

	test("does not offer the server a refresh token it has already refused") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val bodies = mutableListOf<String>()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				bodies += request.body.bodyText()
				respond(
					content = "",
					status = if (bodies.size == 1) HttpStatusCode.Unauthorized else HttpStatusCode.TooManyRequests,
				)
			},
			state,
		)

		api.refresh() shouldBe RefreshOutcome.TransientError
		api.refresh() shouldBe RefreshOutcome.TransientError

		bodies.size shouldBe 3
		bodies[0] shouldContain "refresh-1"
		bodies[1] shouldBe ""
		bodies[2] shouldBe ""
		state.refreshToken shouldBe "refresh-1"
	}

	test("gives up on a refresh the server does not answer in time") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { awaitCancellation() },
			state,
			requestTimeout = 50.milliseconds,
		)

		val refresh = CoroutineScope(Dispatchers.Default).async { api.refresh() }

		withTimeoutOrNull(5.seconds) { refresh.await() } shouldBe RefreshOutcome.TransientError
		state.refreshToken shouldBe "refresh-1"
	}

	test("a sign-out started during a refresh waits for it and revokes the session it obtained") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val refreshArrived = CompletableDeferred<Unit>()
		val answer = CompletableDeferred<Unit>()
		val revoked = mutableListOf<String>()
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				if (request.url.encodedPath.endsWith("auth/logout")) {
					revoked += request.body.bodyText()
					respond(content = "", status = HttpStatusCode.NoContent)
				} else {
					refreshArrived.complete(Unit)
					answer.await()
					respond(content = tokenResponseJson("access-2", "refresh-2"), headers = jsonHeaders)
				}
			},
			state,
		)

		coroutineScope {
			val refresh = async { api.refresh() }
			refreshArrived.await()
			val logout = async { api.logout() }
			delay(50.milliseconds)
			val revokedDuringRefresh = revoked.toList()
			answer.complete(Unit)
			revokedDuringRefresh.shouldBeEmpty()
			refresh.await() shouldBe RefreshOutcome.Refreshed
			logout.await() shouldBe true
		}

		revoked.single() shouldContain "refresh-2"
		state.accessToken shouldBe null
		state.refreshToken shouldBe null
		state.user shouldBe null
	}

	test("a refresh that waited for a confirmed sign-out ends the session without a request") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val refreshArrived = CompletableDeferred<Unit>()
		val answer = CompletableDeferred<Unit>()
		var refreshes = 0
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				if (request.url.encodedPath.endsWith("auth/logout")) {
					respond(content = "", status = HttpStatusCode.NoContent)
				} else {
					refreshes++
					refreshArrived.complete(Unit)
					answer.await()
					respond(content = tokenResponseJson("access-2", "refresh-2"), headers = jsonHeaders)
				}
			},
			state,
		)

		coroutineScope {
			val first = async { api.refresh() }
			refreshArrived.await()
			val logout = async { api.logout() }
			delay(50.milliseconds)
			val second = async { api.refresh() }
			delay(50.milliseconds)
			answer.complete(Unit)
			first.await() shouldBe RefreshOutcome.Refreshed
			logout.await() shouldBe true
			second.await() shouldBe RefreshOutcome.SessionOver
		}

		refreshes shouldBe 1
		state.refreshToken shouldBe null
	}

	test("a refresh that waited for another one takes the session it obtained without a request") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val refreshArrived = CompletableDeferred<Unit>()
		val answer = CompletableDeferred<Unit>()
		var refreshes = 0
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				refreshes++
				refreshArrived.complete(Unit)
				answer.await()
				respond(content = tokenResponseJson("access-2", "refresh-2"), headers = jsonHeaders)
			},
			state,
		)

		coroutineScope {
			val first = async { api.refresh() }
			refreshArrived.await()
			val second = async { api.refresh() }
			delay(50.milliseconds)
			answer.complete(Unit)
			first.await() shouldBe RefreshOutcome.Refreshed
			second.await() shouldBe RefreshOutcome.Refreshed
		}

		refreshes shouldBe 1
		state.accessToken shouldBe "access-2"
		state.refreshToken shouldBe "refresh-2"
	}

	test("keeps the tokens until the server confirms the sign-out, then clears them") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		var url = ""
		var body = ""
		var heldWhileRevoking: String? = null
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { request ->
				url = request.url.toString()
				body = request.body.bodyText()
				heldWhileRevoking = state.refreshToken
				respond(content = "", status = HttpStatusCode.NoContent)
			},
			state,
		)

		api.logout() shouldBe true

		url shouldContain "auth/logout"
		body shouldContain "refresh-1"
		heldWhileRevoking shouldBe "refresh-1"
		state.accessToken shouldBe null
		state.refreshToken shouldBe null
		state.user shouldBe null
	}

	test("stays signed in when the server cannot be reached to sign out") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { throw RuntimeException("connection refused") },
			state,
		)

		api.logout() shouldBe false

		state.accessToken shouldBe "access-1"
		state.refreshToken shouldBe "refresh-1"
		state.user shouldBe sessionUser()
	}

	test("stays signed in when the server answers a sign-out with anything but 204") {
		listOf(
			HttpStatusCode.TooManyRequests,
			HttpStatusCode.InternalServerError,
			HttpStatusCode.OK,
		).forEach { status ->
			withClue(status) {
				val state = WebAuthState()
				state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
				val api = WebAuthApi(
					mockApiClient(expectSuccess = false) { respond(content = "", status = status) },
					state,
				)

				api.logout() shouldBe false

				state.accessToken shouldBe "access-1"
				state.refreshToken shouldBe "refresh-1"
			}
		}
	}

	test("stays signed in when the server does not answer a sign-out in time") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) { awaitCancellation() },
			state,
			requestTimeout = 50.milliseconds,
		)

		val logout = CoroutineScope(Dispatchers.Default).async { api.logout() }

		withTimeoutOrNull(5.seconds) { logout.await() } shouldBe false
		state.refreshToken shouldBe "refresh-1"
	}

	test("a sign-out the caller abandons still finishes and clears the tokens") {
		val state = WebAuthState()
		state.set(accessToken = "access-1", refreshToken = "refresh-1", user = sessionUser())
		val arrived = CompletableDeferred<Unit>()
		val answer = CompletableDeferred<Unit>()
		var answered = false
		val api = WebAuthApi(
			mockApiClient(expectSuccess = false) {
				arrived.complete(Unit)
				answer.await()
				answered = true
				respond(content = "", status = HttpStatusCode.NoContent)
			},
			state,
		)

		val caller = CoroutineScope(Dispatchers.Default).launch { api.logout() }
		arrived.await()
		caller.cancel()
		answer.complete(Unit)
		caller.join()

		answered shouldBe true
		state.refreshToken shouldBe null
	}

	/**
	 * A client on the browser engine, with the JSON support the app's own has, whose `fetch` records
	 * in [requests] the last path segment of each request it is handed and what the request asks the
	 * browser to do with cookies, `default` for `fetch`'s default. It then fails as an unreachable
	 * server would, since only the request matters here.
	 */
	fun recordingClient(requests: MutableList<String>) = HttpClient(Js) {
		expectSuccess = false
		install(ContentNegotiation) { json() }
		engine {
			fetch = { url, init ->
				requests += "${url.substringAfterLast('/')}: ${init?.credentials ?: "default"}"
				Promise.reject("offline".toJsString())
			}
		}
	}

	test("sends the sign-in requests with the browser's cookies when the server's CORS settings allow them") {
		val requests = mutableListOf<String>()
		val api = WebAuthApi(recordingClient(requests), WebAuthState())
		api.sendCookies = true

		api.loginOptions()
		api.exchange(code = "handoff-code", verifier = "verifier")
		api.refresh()
		api.logout()

		requests shouldBe listOf("login: default", "exchange: include", "refresh: include", "logout: include")
	}

	test("leaves the sign-in requests at fetch's default, cookies for the app's own origin only, otherwise") {
		val requests = mutableListOf<String>()
		val api = WebAuthApi(recordingClient(requests), WebAuthState())

		api.exchange(code = "handoff-code", verifier = "verifier")
		api.refresh()
		api.logout()

		requests shouldBe listOf("exchange: default", "refresh: default", "logout: default")
	}
})
