package cz.pizavo.omnisign.ui.model

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.settings_error_scheduler_log_file_not_absolute
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [resolve], which turns a [SettingsError] into the text the settings dialog shows.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsErrorTest : FunSpec({

	test("a scheduler log file that is not an absolute path reads as the message that says why") {
		val message = getString(Res.string.settings_error_scheduler_log_file_not_absolute)
		runComposeUiTest {
			setContent { BasicText(SettingsError.SchedulerLogFileNotAbsolute.resolve()) }

			onNodeWithText(message).assertExists()
		}
	}
})
