package cz.pizavo.omnisign.web.auth

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.gate_retry
import omnisign.composeapp.generated.resources.login_failed
import omnisign.composeapp.generated.resources.login_no_providers
import omnisign.composeapp.generated.resources.login_prompt
import omnisign.composeapp.generated.resources.login_providers_failed
import omnisign.composeapp.generated.resources.login_refused_access_denied
import omnisign.composeapp.generated.resources.login_refused_claims_not_satisfied
import omnisign.composeapp.generated.resources.login_refused_domain_not_allowed
import omnisign.composeapp.generated.resources.login_refused_email_not_verified
import omnisign.composeapp.generated.resources.login_refused_id_token_invalid
import omnisign.composeapp.generated.resources.login_refused_id_token_missing
import omnisign.composeapp.generated.resources.login_refused_id_token_sub_mismatch
import omnisign.composeapp.generated.resources.login_refused_oauth_failed
import omnisign.composeapp.generated.resources.login_refused_userinfo_failed
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [LoginPage]: it offers the providers a click can sign in through, and tells a list that could not be
 * read, which it offers to ask for again, from a server that has no such provider. Of a sign-in that did not succeed
 * it says why, as far as the server gave a reason the app knows.
 */
@OptIn(ExperimentalTestApi::class)
class LoginPageTest : FunSpec({

	/** A provider named [name], of the kind [type]. */
	fun provider(name: String, type: String = "oidc") = LoginOptionsResponse.ProviderInfo(
		name = name,
		displayName = "Sign in with $name",
		type = type,
		loginUrl = "/auth/redirect/$name",
	)

	/** Show the page of a server whose providers are [options], calling back into the lists and counters given. */
	fun ComposeUiTest.show(
		options: OperationResult<List<LoginOptionsResponse.ProviderInfo>>?,
		loginFailed: Boolean = false,
		refusal: LoginRefusal? = null,
		onLogin: (LoginOptionsResponse.ProviderInfo) -> Unit = {},
		onRetry: () -> Unit = {},
	) = setContent {
		LumoTheme { LoginPage(organizationName = null, loginFailed, refusal, options, onLogin, onRetry) }
	}

	test("offers each provider a click can sign in through, and starts the sign-in of the one clicked") {
		val prompt = getString(Res.string.login_prompt)
		val chosen = mutableListOf<LoginOptionsResponse.ProviderInfo>()
		runComposeUiTest {
			show(
				listOf(provider("corp"), provider("legacy", type = "saml"), provider("eduid")).right(),
				onLogin = { chosen += it },
			)

			onNodeWithText(prompt).assertExists()
			onAllNodes(hasClickAction()).assertCountEquals(2)
			onNodeWithText("Sign in with eduid").performClick()
		}

		chosen shouldContainExactly listOf(provider("eduid"))
	}

	test("says that the providers could not be read, and asks for them again when the user wants to") {
		val prompt = getString(Res.string.login_prompt)
		val failed = getString(Res.string.login_providers_failed)
		val noProviders = getString(Res.string.login_no_providers)
		val retry = getString(Res.string.gate_retry)
		var retries = 0
		runComposeUiTest {
			show(ConfigurationError.loadFromServerFailed().left(), onRetry = { retries++ })

			onNodeWithText(failed).assertExists()
			onAllNodesWithText(noProviders).assertCountEquals(0)
			onAllNodesWithText(prompt).assertCountEquals(0)
			onNodeWithText(retry).performClick()
		}

		retries shouldBe 1
	}

	test("says that a server without a provider a click can sign in through has none, and offers no retry") {
		val failed = getString(Res.string.login_providers_failed)
		val noProviders = getString(Res.string.login_no_providers)
		listOf(emptyList(), listOf(provider("legacy", type = "saml"))).forEach { providers ->
			runComposeUiTest {
				show(providers.right())

				onNodeWithText(noProviders).assertExists()
				onAllNodesWithText(failed).assertCountEquals(0)
				onAllNodes(hasClickAction()).assertCountEquals(0)
			}
		}
	}

	test("only waits while the providers are being read") {
		val failed = getString(Res.string.login_providers_failed)
		val noProviders = getString(Res.string.login_no_providers)
		runComposeUiTest {
			show(options = null)

			onAllNodesWithText(noProviders).assertCountEquals(0)
			onAllNodesWithText(failed).assertCountEquals(0)
			onAllNodes(hasClickAction()).assertCountEquals(0)
		}
	}

	test("says that the last sign-in could not be completed only when it could not") {
		val loginFailed = getString(Res.string.login_failed)
		runComposeUiTest {
			show(listOf(provider("corp")).right(), loginFailed = true)

			onNodeWithText(loginFailed).assertExists()
		}
		runComposeUiTest {
			show(listOf(provider("corp")).right(), loginFailed = false)

			onAllNodesWithText(loginFailed).assertCountEquals(0)
		}
	}

	test("says of each refusal of the server what it means, in place of the general text") {
		val loginFailed = getString(Res.string.login_failed)
		val texts = mapOf(
			LoginRefusal.ACCESS_DENIED to getString(Res.string.login_refused_access_denied),
			LoginRefusal.OAUTH_FAILED to getString(Res.string.login_refused_oauth_failed),
			LoginRefusal.ID_TOKEN_MISSING to getString(Res.string.login_refused_id_token_missing),
			LoginRefusal.ID_TOKEN_INVALID to getString(Res.string.login_refused_id_token_invalid),
			LoginRefusal.ID_TOKEN_SUB_MISMATCH to getString(Res.string.login_refused_id_token_sub_mismatch),
			LoginRefusal.USERINFO_FAILED to getString(Res.string.login_refused_userinfo_failed),
			LoginRefusal.DOMAIN_NOT_ALLOWED to getString(Res.string.login_refused_domain_not_allowed),
			LoginRefusal.EMAIL_NOT_VERIFIED to getString(Res.string.login_refused_email_not_verified),
			LoginRefusal.CLAIMS_NOT_SATISFIED to getString(Res.string.login_refused_claims_not_satisfied),
		)
		texts.keys shouldBe LoginRefusal.entries.toSet()

		texts.forEach { (refusal, text) ->
			withClue(refusal) {
				runComposeUiTest {
					show(listOf(provider("corp")).right(), loginFailed = true, refusal = refusal)

					onNodeWithText(text).assertExists()
					onAllNodesWithText(loginFailed).assertCountEquals(0)
					onNodeWithText("Sign in with corp").assertExists()
				}
			}
		}
	}
})
