package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.model.SignOutStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_close
import omnisign.composeapp.generated.resources.logout_failed_text
import omnisign.composeapp.generated.resources.logout_failed_title
import omnisign.composeapp.generated.resources.logout_in_progress
import omnisign.composeapp.generated.resources.logout_retry
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [SignOutDialog]: what it shows for each state of a sign-out, and which callback each
 * button of the failure dialog runs.
 */
@OptIn(ExperimentalTestApi::class)
class SignOutDialogTest : FunSpec({

	test("shows nothing while no sign-out is under way") {
		val signingOut = getString(Res.string.logout_in_progress)
		val failed = getString(Res.string.logout_failed_title)
		runComposeUiTest {
			setContent { SignOutDialog(SignOutStatus.IDLE, onRetry = {}, onDismiss = {}) }

			onAllNodesWithText(signingOut).assertCountEquals(0)
			onAllNodesWithText(failed).assertCountEquals(0)
		}
	}

	test("shows a sign-out under way without a button to dismiss it") {
		val signingOut = getString(Res.string.logout_in_progress)
		val retry = getString(Res.string.logout_retry)
		val close = getString(Res.string.action_close)
		runComposeUiTest {
			setContent { SignOutDialog(SignOutStatus.SIGNING_OUT, onRetry = {}, onDismiss = {}) }

			onNodeWithText(signingOut).assertExists()
			onAllNodes(hasClickAction()).assertCountEquals(0)
			onAllNodesWithText(retry).assertCountEquals(0)
			onAllNodesWithText(close).assertCountEquals(0)
		}
	}

	test("says a failed sign-out left the user signed in, and Try again starts it again") {
		val title = getString(Res.string.logout_failed_title)
		val text = getString(Res.string.logout_failed_text)
		val retry = getString(Res.string.logout_retry)
		var retries = 0
		var dismissals = 0
		runComposeUiTest {
			setContent {
				SignOutDialog(SignOutStatus.FAILED, onRetry = { retries++ }, onDismiss = { dismissals++ })
			}

			onNodeWithText(title).assertExists()
			onNodeWithText(text).assertExists()
			onNodeWithText(retry).performClick()
		}

		retries shouldBe 1
		dismissals shouldBe 0
	}

	test("Close dismisses the report of a failed sign-out without starting it again") {
		val close = getString(Res.string.action_close)
		var retries = 0
		var dismissals = 0
		runComposeUiTest {
			setContent {
				SignOutDialog(SignOutStatus.FAILED, onRetry = { retries++ }, onDismiss = { dismissals++ })
			}

			onNodeWithText(close).performClick()
		}

		retries shouldBe 0
		dismissals shouldBe 1
	}
})
