package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.label_log_file_optional
import omnisign.composeapp.generated.resources.scheduler_log_file_placeholder_windows
import omnisign.composeapp.generated.resources.settings_error_scheduler_log_file_not_absolute
import org.jetbrains.compose.resources.getString
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString

/**
 * UI tests for the log file field of [SchedulerSection]: a path that is not absolute is marked with the reason the
 * settings cannot be saved until it is one, and the field's example is a path it accepts.
 */
@OptIn(ExperimentalTestApi::class)
class SchedulerSectionTest : FunSpec({

	test("a log file that is not an absolute path is marked until it is one") {
		val logLabel = getString(Res.string.label_log_file_optional)
		val notAbsolute = getString(Res.string.settings_error_scheduler_log_file_not_absolute)
		val absolute = Path("renew.log").absolutePathString()
		var state by mutableStateOf(GlobalConfigEditState(schedulerLogFile = "renew.log"))
		runComposeUiTest {
			setContent {
				Column { SchedulerSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNodeWithText(notAbsolute).assertExists()

			onNode(hasSetTextAction() and hasText(logLabel)).performTextReplacement(absolute)
			onNodeWithText(notAbsolute).assertDoesNotExist()
		}

		state.schedulerLogFile shouldBe absolute
	}

	test("the log file's example is a path the field accepts, the one for Windows written with backslashes") {
		getString(Res.string.scheduler_log_file_placeholder_windows) shouldBe
				"C:\\Users\\user\\AppData\\Local\\omnisign\\renew.log"
		val example = getString(schedulerLogFileExample())
		GlobalConfigEditState(schedulerLogFile = example).isSchedulerLogFileValid.shouldBeTrue()
	}
})
