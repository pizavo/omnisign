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
import omnisign.composeapp.generated.resources.scheduler_needs_lingering
import omnisign.composeapp.generated.resources.settings_error_scheduler_log_file_not_absolute
import org.jetbrains.compose.resources.getString
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString

/**
 * UI tests for [SchedulerSection]: the log file field marks a path that is not absolute with the reason the
 * settings cannot be saved until it is one, and its example is a path it accepts; a job that stops running while
 * the user is logged out is called out.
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

	test("a job that stops while the user is logged out is called out, with how to keep it running") {
		val lingering = getString(Res.string.scheduler_needs_lingering)
		runComposeUiTest {
			setContent {
				Column {
					SchedulerSection(
						state = GlobalConfigEditState(schedulerInstalled = true, schedulerNeedsLingering = true),
						onFieldChange = {},
					)
				}
			}
			onNodeWithText(lingering).assertExists()
		}
		runComposeUiTest {
			setContent {
				Column { SchedulerSection(state = GlobalConfigEditState(schedulerInstalled = true), onFieldChange = {}) }
			}
			onNodeWithText(lingering).assertDoesNotExist()
		}
	}

	test("the log file's example is a path the field accepts, the one for Windows written with backslashes") {
		getString(Res.string.scheduler_log_file_placeholder_windows) shouldBe
				"C:\\Users\\user\\AppData\\Local\\omnisign\\renew.log"
		val example = getString(schedulerLogFileExample())
		GlobalConfigEditState(schedulerLogFile = example).isSchedulerLogFileValid.shouldBeTrue()
	}
})
