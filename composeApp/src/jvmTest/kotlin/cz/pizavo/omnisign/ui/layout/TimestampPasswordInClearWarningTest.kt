package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.warning_timestamp_password_in_clear
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [TimestampPasswordInClearWarning]: the warning shows for a timestamp server reached over
 * plain http with a username, whatever the case of the scheme and the spaces around the URL, and
 * nothing shows for https, for no username or for no URL. Shown, it keeps a 4 dp gap from the field
 * above it, and its icon and a 4 dp gap stand before the text.
 */
@OptIn(ExperimentalTestApi::class)
class TimestampPasswordInClearWarningTest : FunSpec({

	/** Whether the warning shows for a timestamp server at [url] that [username] logs in to. */
	suspend fun warns(url: String, username: String): Boolean {
		val warning = getString(Res.string.warning_timestamp_password_in_clear)
		var shown = false
		runComposeUiTest {
			setContent { LumoTheme { TimestampPasswordInClearWarning(url = url, username = username) } }
			shown = onAllNodesWithText(warning).fetchSemanticsNodes().isNotEmpty()
		}
		return shown
	}

	test("warns that a plain http server with a username receives the password in clear text") {
		warns("http://tsa.example.com/tsr", "alice") shouldBe true
		warns(" HTTP://tsa.example.com", "alice") shouldBe true
	}

	test("shows nothing for https, for a blank username or for an empty URL") {
		warns("https://tsa.example.com/tsr", "alice") shouldBe false
		warns("http://tsa.example.com/tsr", " ") shouldBe false
		warns("", "alice") shouldBe false
	}

	test("the warning keeps a 4 dp gap above it, and its 14 dp icon and a 4 dp gap before its text") {
		val warning = getString(Res.string.warning_timestamp_password_in_clear)
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column { TimestampPasswordInClearWarning(url = "http://tsa.example.com", username = "alice") }
				}
			}
			val bounds = onNodeWithText(warning).getBoundsInRoot()

			bounds.top.value shouldBe (4f plusOrMinus 0.5f)
			bounds.left.value shouldBe (18f plusOrMinus 0.5f)
		}
	}
})
