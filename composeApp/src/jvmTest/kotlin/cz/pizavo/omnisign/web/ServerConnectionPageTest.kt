package cz.pizavo.omnisign.web

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.gate_retry
import omnisign.composeapp.generated.resources.server_unreachable_heading
import omnisign.composeapp.generated.resources.server_unreachable_text
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [ServerConnectionPage]: it only waits while the server is being asked, and says that the server cannot
 * be reached, with a button that asks it again, once it has not answered.
 */
@OptIn(ExperimentalTestApi::class)
class ServerConnectionPageTest : FunSpec({

	test("offers nothing while the server is being asked, under the deployment's name") {
		val heading = getString(Res.string.server_unreachable_heading)
		runComposeUiTest {
			setContent {
				LumoTheme { ServerConnectionPage(organizationName = "Acme", unreachable = false, onRetry = {}) }
			}

			onNodeWithText("Acme").assertExists()
			onAllNodesWithText(heading).assertCountEquals(0)
			onAllNodes(hasClickAction()).assertCountEquals(0)
		}
	}

	test("says that the server cannot be reached, and asks it again when the user wants to") {
		val heading = getString(Res.string.server_unreachable_heading)
		val text = getString(Res.string.server_unreachable_text)
		val retry = getString(Res.string.gate_retry)
		var retries = 0
		runComposeUiTest {
			setContent {
				LumoTheme {
					ServerConnectionPage(organizationName = null, unreachable = true, onRetry = { retries++ })
				}
			}

			onNodeWithText("OmniSign").assertExists()
			onNodeWithText(heading).assertExists()
			onNodeWithText(text).assertExists()
			onNodeWithText(retry).performClick()
		}

		retries shouldBe 1
	}
})
