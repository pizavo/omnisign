package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.platform.isBlankOrAbsoluteFilePath
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_add
import omnisign.composeapp.generated.resources.label_log_file_optional
import omnisign.composeapp.generated.resources.renewaljobs_error_log_file_not_absolute
import omnisign.composeapp.generated.resources.renewaljobs_field_globs_label
import omnisign.composeapp.generated.resources.renewaljobs_field_log_file_placeholder_windows
import omnisign.composeapp.generated.resources.renewaljobs_field_name_label
import org.jetbrains.compose.resources.getString
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString

/**
 * UI tests for the log file of the add form in [RenewalJobsSection]: **Add** refuses a path that is not absolute and
 * takes one of spaces for none, and the field's example is a path the form accepts.
 */
@OptIn(ExperimentalTestApi::class)
class RenewalJobAddFormTest : FunSpec({

	val dir = tempdir().toPath().toString()

	test("Add refuses a log file that is not an absolute path, and adds the job once it is one") {
		val nameLabel = getString(Res.string.renewaljobs_field_name_label)
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val logLabel = getString(Res.string.label_log_file_optional)
		val add = getString(Res.string.action_add)
		val notAbsolute = getString(Res.string.renewaljobs_error_log_file_not_absolute)
		val logFile = Path(dir, "renewal.log").absolutePathString()
		var state by mutableStateOf(GlobalConfigEditState())
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNode(hasSetTextAction() and hasText(globsLabel)).performTextInput("$dir/*.pdf")
			onNode(hasSetTextAction() and hasText(logLabel)).performTextInput("renewal.log")
			onNode(hasText(add) and hasClickAction()).performClick()
			onNodeWithText(notAbsolute).assertExists()
			state.renewalJobs.shouldBeEmpty()

			onNode(hasSetTextAction() and hasText(logLabel)).performTextReplacement(logFile)
			onNodeWithText(notAbsolute).assertDoesNotExist()
			onNode(hasText(add) and hasClickAction()).performClick()
			waitForIdle()
		}

		state.renewalJobs.single().logFile shouldBe logFile
	}

	test("Add takes a log file of spaces for none") {
		val nameLabel = getString(Res.string.renewaljobs_field_name_label)
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val logLabel = getString(Res.string.label_log_file_optional)
		val add = getString(Res.string.action_add)
		var state by mutableStateOf(GlobalConfigEditState())
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNode(hasSetTextAction() and hasText(globsLabel)).performTextInput("$dir/*.pdf")
			onNode(hasSetTextAction() and hasText(logLabel)).performTextInput("   ")
			onNode(hasText(add) and hasClickAction()).performClick()
			waitForIdle()
		}

		state.renewalJobs.single().logFile.shouldBeNull()
	}

	test("the log file's example is a path the form accepts, the one for Windows written with backslashes") {
		getString(Res.string.renewaljobs_field_log_file_placeholder_windows) shouldBe
				"C:\\Users\\user\\AppData\\Local\\omnisign\\omnisign-renewal.log"
		isBlankOrAbsoluteFilePath(getString(renewalJobLogFileExample())).shouldBeTrue()
	}
})
