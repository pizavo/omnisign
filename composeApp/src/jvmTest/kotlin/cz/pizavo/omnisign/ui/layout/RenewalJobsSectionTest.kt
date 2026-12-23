package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.RenewalJobAddError
import cz.pizavo.omnisign.ui.platform.absoluteGlobExample
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_add
import omnisign.composeapp.generated.resources.label_buffer_days
import omnisign.composeapp.generated.resources.renewaljobs_chip_remove_content_desc
import omnisign.composeapp.generated.resources.renewaljobs_error_backups_invalid
import omnisign.composeapp.generated.resources.renewaljobs_error_buffer_days_invalid
import omnisign.composeapp.generated.resources.renewaljobs_error_glob_required
import omnisign.composeapp.generated.resources.renewaljobs_error_globs_rejected
import omnisign.composeapp.generated.resources.renewaljobs_field_backups_label
import omnisign.composeapp.generated.resources.renewaljobs_field_globs_label
import omnisign.composeapp.generated.resources.renewaljobs_field_name_label
import org.jetbrains.compose.resources.getString

/**
 * UI tests for the glob field of [RenewalJobsSection]: a comma or semicolon in a folder name or in a group stays in its
 * glob, whether Enter or Add takes the text, while a list of globs still splits before each path, and an edit clears
 * the error about the globs the field refused. Add names what keeps it from adding a job, a name that is taken
 * included.
 */
@OptIn(ExperimentalTestApi::class)
class RenewalJobsSectionTest : FunSpec({

	val dir = tempdir().toPath().toString()

	test("a comma typed in a folder name stays in the field, and Enter adds the glob whole") {
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val glob = "$dir/Smith, John/**/*.pdf"
		val removeChip = getString(Res.string.renewaljobs_chip_remove_content_desc, glob)
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = GlobalConfigEditState(), onFieldChange = {}) }
			}
			val field = onNode(hasSetTextAction() and hasText(globsLabel))
			field.performTextInput("$dir/Smith,")
			field.assert(hasText("$dir/Smith,"))
			field.performTextInput(" John/**/*.pdf")
			field.performImeAction()
			onNodeWithContentDescription(removeChip).assertExists()
		}
	}

	test("Add keeps the comma of a group and of a folder name, and splits a list before each path") {
		val nameLabel = getString(Res.string.renewaljobs_field_name_label)
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val add = getString(Res.string.action_add)
		var state by mutableStateOf(GlobalConfigEditState())
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNode(hasSetTextAction() and hasText(globsLabel))
				.performTextInput("$dir/{in,out}/*.pdf; $dir/Smith, John/*.pdf, $dir/ACME; Ltd/*.pdf")
			onNode(hasText(add) and hasClickAction()).performClick()
			waitForIdle()
		}

		state.renewalJobs.single().globs shouldBe listOf(
			"$dir/{in,out}/*.pdf",
			"$dir/Smith, John/*.pdf",
			"$dir/ACME; Ltd/*.pdf",
		)
	}

	test("typing into the field clears the error about the globs it refused") {
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val refused = getString(Res.string.renewaljobs_error_globs_rejected, absoluteGlobExample(), "docs/*.pdf")
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = GlobalConfigEditState(), onFieldChange = {}) }
			}
			val field = onNode(hasSetTextAction() and hasText(globsLabel))
			field.performTextInput("docs/*.pdf")
			field.performImeAction()
			onNodeWithText(refused).assertExists()
			field.performTextInput("x")
			onNodeWithText(refused).assertDoesNotExist()
		}
	}

	test("Add names a missing glob, then a wrong number of buffer days, then one of backups, and adds no job") {
		val nameLabel = getString(Res.string.renewaljobs_field_name_label)
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val bufferLabel = getString(Res.string.label_buffer_days)
		val backupsLabel = getString(Res.string.renewaljobs_field_backups_label)
		val add = getString(Res.string.action_add)
		val globRequired = getString(Res.string.renewaljobs_error_glob_required)
		val bufferDaysInvalid = getString(Res.string.renewaljobs_error_buffer_days_invalid)
		val backupsInvalid = getString(Res.string.renewaljobs_error_backups_invalid)
		var state by mutableStateOf(GlobalConfigEditState())
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = state, onFieldChange = { state = it(state) }) }
			}
			val addButton = onNode(hasText(add) and hasClickAction())
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")

			onNode(hasSetTextAction() and hasText(globsLabel)).performTextInput(";")
			addButton.performClick()
			onNodeWithText(globRequired).assertExists()

			onNode(hasSetTextAction() and hasText(globsLabel)).performTextReplacement("$dir/*.pdf")
			onNode(hasSetTextAction() and hasText(bufferLabel)).performTextReplacement("0")
			addButton.performClick()
			onNodeWithText(bufferDaysInvalid).assertExists()

			onNode(hasSetTextAction() and hasText(bufferLabel)).performTextReplacement("1")
			onNode(hasSetTextAction() and hasText(backupsLabel)).performTextReplacement("-1")
			addButton.performClick()
			onNodeWithText(backupsInvalid).assertExists()
			state.renewalJobs.shouldBeEmpty()

			onNode(hasSetTextAction() and hasText(backupsLabel)).performTextReplacement("0")
			onNodeWithText(backupsInvalid).assertDoesNotExist()
			addButton.performClick()
			waitForIdle()
		}

		val job = state.renewalJobs.single()
		job.renewalBufferDays shouldBe 1
		job.backupRetention shouldBe 0
	}

	test("Add refuses a job whose name another one has, and keeps that one as it is") {
		val nameLabel = getString(Res.string.renewaljobs_field_name_label)
		val globsLabel = getString(Res.string.renewaljobs_field_globs_label)
		val add = getString(Res.string.action_add)
		val archive = RenewalJob(name = "Archive", globs = listOf("$dir/*.pdf"))
		var state by mutableStateOf(GlobalConfigEditState(renewalJobs = listOf(archive)))
		runComposeUiTest {
			setContent {
				Column { RenewalJobsSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNode(hasSetTextAction() and hasText(globsLabel)).performTextInput("$dir/in/*.pdf")
			onNode(hasText(add) and hasClickAction()).performClick()
			waitForIdle()
		}

		state.renewalJobAddError shouldBe RenewalJobAddError.JobAlreadyExists("Archive")
		state.renewalJobs shouldBe listOf(archive)
	}
})
