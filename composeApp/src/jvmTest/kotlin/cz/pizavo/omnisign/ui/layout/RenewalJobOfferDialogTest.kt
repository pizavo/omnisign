package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.ui.model.RenewalJobOfferState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.label_buffer_days
import omnisign.composeapp.generated.resources.label_log_file_optional
import omnisign.composeapp.generated.resources.renewaloffer_create_assign
import omnisign.composeapp.generated.resources.renewaloffer_name_label
import omnisign.composeapp.generated.resources.renewaljobs_error_buffer_days_invalid
import omnisign.composeapp.generated.resources.renewaljobs_error_log_file_not_absolute
import org.jetbrains.compose.resources.getString
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString

/**
 * UI tests for [RenewalJobOfferDialog]: the job that Create & assign makes names the saved file alone, through a glob
 * written from the file's path, so that a `[` or `{` in that path is not read as a wildcard, and it is made only with
 * buffer days that are a whole number greater than zero and, when it has a log file, an absolute path to it, the
 * dialog saying why it is not made otherwise.
 */
@OptIn(ExperimentalTestApi::class)
class RenewalJobOfferDialogTest : FunSpec({

	test("Create & assign makes a job whose glob names the saved file alone, whatever brackets its path holds") {
		val nameLabel = getString(Res.string.renewaloffer_name_label)
		val createAndAssign = getString(Res.string.renewaloffer_create_assign)
		val created = mutableListOf<RenewalJob>()
		runComposeUiTest {
			setContent {
				RenewalJobOfferDialog(
					state = RenewalJobOfferState(outputFile = "C:/Docs/Faktura [2024-01] {x}-signed.pdf"),
					onAssignExisting = {},
					onCreateNew = { created += it },
					onDismiss = {},
				)
			}

			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNodeWithText(createAndAssign).performClick()
		}

		created.single().name shouldBe "Archive"
		created.single().globs shouldBe listOf("C:/Docs/Faktura [[]2024-01] [{]x}-signed.pdf")
	}

	test("Create & assign stays disabled, and says why, until the buffer days are a whole number above zero") {
		val nameLabel = getString(Res.string.renewaloffer_name_label)
		val bufferLabel = getString(Res.string.label_buffer_days)
		val createAndAssign = getString(Res.string.renewaloffer_create_assign)
		val invalid = getString(Res.string.renewaljobs_error_buffer_days_invalid)
		val created = mutableListOf<RenewalJob>()
		runComposeUiTest {
			setContent {
				RenewalJobOfferDialog(
					state = RenewalJobOfferState(outputFile = "C:/Docs/contract-signed.pdf"),
					onAssignExisting = {},
					onCreateNew = { created += it },
					onDismiss = {},
				)
			}
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNodeWithText(createAndAssign).assertIsEnabled()
			onNodeWithText(invalid).assertDoesNotExist()

			for (typed in listOf("0", "-30", "thirty", "")) {
				onNode(hasSetTextAction() and hasText(bufferLabel)).performTextReplacement(typed)
				onNodeWithText(invalid).assertExists()
				onNodeWithText(createAndAssign).assertIsNotEnabled().performClick()
			}
			created.shouldBeEmpty()

			onNode(hasSetTextAction() and hasText(bufferLabel)).performTextReplacement("1")
			onNodeWithText(invalid).assertDoesNotExist()
			onNodeWithText(createAndAssign).performClick()
		}

		created.single().renewalBufferDays shouldBe 1
	}

	test("Create & assign stays disabled, and says why, while the log file is not an absolute path") {
		val nameLabel = getString(Res.string.renewaloffer_name_label)
		val logLabel = getString(Res.string.label_log_file_optional)
		val createAndAssign = getString(Res.string.renewaloffer_create_assign)
		val notAbsolute = getString(Res.string.renewaljobs_error_log_file_not_absolute)
		val logFile = Path("renewal.log").absolutePathString()
		val created = mutableListOf<RenewalJob>()
		runComposeUiTest {
			setContent {
				RenewalJobOfferDialog(
					state = RenewalJobOfferState(outputFile = "C:/Docs/contract-signed.pdf"),
					onAssignExisting = {},
					onCreateNew = { created += it },
					onDismiss = {},
				)
			}
			onNode(hasSetTextAction() and hasText(nameLabel)).performTextInput("Archive")
			onNode(hasSetTextAction() and hasText(logLabel)).performTextInput("   ")
			onNodeWithText(notAbsolute).assertDoesNotExist()
			onNodeWithText(createAndAssign).assertIsEnabled()

			onNode(hasSetTextAction() and hasText(logLabel)).performTextReplacement("renewal.log")
			onNodeWithText(notAbsolute).assertExists()
			onNodeWithText(createAndAssign).assertIsNotEnabled().performClick()
			created.shouldBeEmpty()

			onNode(hasSetTextAction() and hasText(logLabel)).performTextReplacement(" $logFile ")
			onNodeWithText(notAbsolute).assertDoesNotExist()
			onNodeWithText(createAndAssign).performClick()
		}

		created.single().logFile shouldBe logFile
	}
})
