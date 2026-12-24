package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.api.model.responses.SessionResponse
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.testing.mockAuthApi
import cz.pizavo.omnisign.ui.platform.StorageRefusal
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.browser.window
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [establishSession]: what the login screen is told of the sign-in this page load returned from, and that
 * nothing of that sign-in is left in the address bar or the tab's storage; and [startLogin]: what leaves the browser
 * with a sign-in. Neither throws in a browser that refuses the app its storage, where a sign-in is not started, and
 * one that returns is told apart from one the server refused.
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
		takeStoredVerifier() shouldBe StoredVerifier.Missing
	}

	/** A provider the user can choose on the login screen. */
	val provider = LoginOptionsResponse.ProviderInfo(
		name = "corp",
		displayName = "Sign in with corp",
		type = "oidc",
		loginUrl = "/auth/redirect/corp",
	)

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

	test("says that the browser blocks site data when it does not hand out the verifier of a hand-off code") {
		listOf(StorageRefusal.ACCESS, StorageRefusal.READING).forEach { refusal ->
			withClue(refusal) {
				asked.clear()
				returnWith("?code=handoff-123")

				refusal.during {
					establishSession(server("/auth/exchange")) shouldBe
						SessionOutcome(authenticated = false, loginFailed = true, siteDataBlocked = true)
				}

				asked shouldContainExactly listOf("/auth/refresh")
				window.location.search shouldBe ""
			}
		}
	}

	test("redeems a hand-off code whose verifier the browser hands out, though it takes no further data") {
		returnWith("?code=handoff-123")

		StorageRefusal.WRITING.during {
			establishSession(server("/auth/exchange")) shouldBe SessionOutcome(authenticated = true)
		}

		asked shouldContainExactly listOf("/auth/exchange")
		nothingShouldBeLeft()
	}

	test("resumes a session the browser still holds, whatever it blocks, and says nothing of it") {
		StorageRefusal.entries.forEach { refusal ->
			withClue(refusal) {
				returnWith("?code=handoff-123")

				refusal.during {
					establishSession(server("/auth/refresh")) shouldBe SessionOutcome(authenticated = true)
				}
			}
		}
	}

	test("says why the server refused the sign-in, and nothing of site data, in a browser that blocks it") {
		StorageRefusal.entries.forEach { refusal ->
			withClue(refusal) {
				returnWith("?error=ACCESS_DENIED")

				refusal.during {
					establishSession(server()) shouldBe SessionOutcome(
						authenticated = false,
						loginFailed = true,
						refusal = LoginRefusal.ACCESS_DENIED,
					)
				}

				window.location.search shouldBe ""
			}
		}
	}

	test("leaves for the chosen provider with the challenge of a verifier that stays in the tab")
		.config(timeout = 10.seconds) {
			val left = mutableListOf<String>()

			startLogin("https://api.omnisign.test/", provider) { left += it } shouldBe true

			val verifier = takeStoredVerifier().shouldBeInstanceOf<StoredVerifier.Kept>().value
			val challenge = left.single().substringAfter("&handoffChallenge=")
			left shouldContainExactly listOf(
				"https://api.omnisign.test/auth/redirect/corp?returnTo=${encodeUriComponent(returnToUrl())}" +
					"&handoffChallenge=$challenge",
			)
			challenge.length shouldBe 43
			left.single().contains(verifier) shouldBe false
		}

	test("stays on the login screen when the browser does not keep the verifier, whichever way it refuses")
		.config(timeout = 10.seconds) {
			val left = mutableListOf<String>()

			StorageRefusal.entries.forEach { refusal ->
				withClue(refusal) {
					refusal.during { startLogin("", provider) { left += it } shouldBe false }
				}
			}

			left.shouldBeEmpty()
		}

	test("says nothing of a sign-in when the page load is no return from one") {
		window.history.replaceState(null, "", window.location.pathname)

		establishSession(server()) shouldBe SessionOutcome(authenticated = false)

		asked shouldContainExactly listOf("/auth/refresh")
	}
})
