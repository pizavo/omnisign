package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.testing.mockApiClient
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.client.engine.mock.respond

/**
 * Verifies [signInApi]: the boot gets the app's [WebAuthApi] only from a server that requires a
 * sign-in, set to send the browser's cookies exactly when that server's CORS settings allow them.
 */
class SignInApiTest : FunSpec({

	/** The capabilities of a server, with [authEnabled] and [corsAllowsCredentials] as given. */
	fun capabilities(authEnabled: Boolean, corsAllowsCredentials: Boolean) = CapabilitiesResponse(
		allowedOperations = listOf("VALIDATE"),
		profiles = emptyList(),
		maxFileSize = 1024,
		authEnabled = authEnabled,
		corsAllowsCredentials = corsAllowsCredentials,
	)

	/** A [WebAuthApi] whose client answers every request with an empty `200`. */
	fun authApi() = WebAuthApi(mockApiClient(expectSuccess = false) { respond("") }, WebAuthState())

	test("gives the app's API, sending the cookies, for a server whose CORS settings allow them") {
		val app = authApi()

		val api = signInApi(capabilities(authEnabled = true, corsAllowsCredentials = true)) { app }

		api shouldBeSameInstanceAs app
		app.sendCookies shouldBe true
	}

	test("gives the app's API, leaving the cookies to fetch's default, for a server that does not allow them") {
		val app = authApi().apply { sendCookies = true }

		val api = signInApi(capabilities(authEnabled = true, corsAllowsCredentials = false)) { app }

		api shouldBeSameInstanceAs app
		app.sendCookies shouldBe false
	}

	test("gives no API, and asks for none, when the server requires no sign-in") {
		var asked = false

		val api = signInApi(capabilities(authEnabled = false, corsAllowsCredentials = true)) {
			asked = true
			authApi()
		}

		api.shouldBeNull()
		asked shouldBe false
	}

	test("gives no API, and asks for none, when the boot could not read the capabilities") {
		var asked = false

		val api = signInApi(null) {
			asked = true
			authApi()
		}

		api.shouldBeNull()
		asked shouldBe false
	}
})
