package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.api.model.responses.SessionResponse
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.testing.mockAuthApi
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.browser.window
import kotlinx.serialization.json.Json

/**
 * Verifies [establishSession]: what the login screen is told of the sign-in this page load returned from, and that
 * nothing of that sign-in is left in the address bar or the tab's storage.
 *
 * The address and the tab's storage are the real ones of the page the runner serves, and are restored after each
 * test.
 */
class WebAuthGateTest : FunSpec({

	var originalHref = ""
	val asked = mutableListOf<String>()

	beforeTest {
		originalHref = window.location.href
		takeStoredVerifier()
		asked.clear()
	}

	afterTest {
		window.history.replaceState(null, "", originalHref)
		takeStoredVerifier()
	}

	/** Load the page with [query] in its address, as a sign-in that this tab started returns to it. */
	fun returnWith(query: String) {
		window.history.replaceState(null, "", window.location.pathname + query)
		storeVerifier("verifier-1")
	}

	/** A server that gives a session at each of [paths] and refuses every other request, noted in [asked]. */
	fun server(vararg paths: String): WebAuthApi = mockAuthApi { request ->
		asked += request.url.encodedPath
		if (request.url.encodedPath in paths) {
			val session = SessionResponse("user-1", "signer@example.com", "Signer", "corp")
			respond(
				Json.encodeToString(TokenResponse("access", "refresh", 300, user = session)),
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
			)
		} else {
			respond("", HttpStatusCode.Unauthorized)
		}
	}

	/** Check that neither the address bar nor the tab's storage holds anything of the sign-in. */
	fun nothingShouldBeLeft() {
		window.location.search shouldBe ""
		takeStoredVerifier().shouldBeNull()
	}

	test("says why the server refused the sign-in, without redeeming anything") {
		LoginRefusal.entries.forEach { refusal ->
			withClue(refusal) {
				asked.clear()
				returnWith("?error=${refusal.name}")

				establishSession(server()) shouldBe
					SessionOutcome(authenticated = false, loginFailed = true, refusal = refusal)

				asked shouldContainExactly listOf("/auth/refresh")
				nothingShouldBeLeft()
			}
		}
	}

	test("says only that the sign-in failed for a refusal it does not know") {
		returnWith("?error=" + encodeUriComponent("Call +1 555 0100 to unlock your account"))

		establishSession(server()) shouldBe SessionOutcome(authenticated = false, loginFailed = true)

		nothingShouldBeLeft()
	}

	test("resumes a session the browser still holds after a refused sign-in, and says nothing of it") {
		returnWith("?error=ACCESS_DENIED")

		establishSession(server("/auth/refresh")) shouldBe SessionOutcome(authenticated = true)

		nothingShouldBeLeft()
	}

	test("redeems a hand-off code, whatever refusal the address names beside it") {
		returnWith("?code=handoff-123&error=ACCESS_DENIED")

		establishSession(server("/auth/exchange")) shouldBe SessionOutcome(authenticated = true)

		asked shouldContainExactly listOf("/auth/exchange")
		nothingShouldBeLeft()
	}

	test("says that the sign-in failed when its hand-off code cannot be redeemed") {
		listOf("?code=spent", "?code=spent&error=ACCESS_DENIED").forEach { query ->
			withClue(query) {
				returnWith(query)

				establishSession(server()) shouldBe SessionOutcome(authenticated = false, loginFailed = true)

				nothingShouldBeLeft()
			}
		}
	}

	test("says nothing of a sign-in when the page load is no return from one") {
		window.history.replaceState(null, "", window.location.pathname)

		establishSession(server()) shouldBe SessionOutcome(authenticated = false)

		asked shouldContainExactly listOf("/auth/refresh")
	}
})
