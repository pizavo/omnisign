package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.ui.model.RenewalJobOfferState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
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
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString

/**
 * UI tests for [RenewalJobOfferDialog]: the job that Create & assign makes names the saved file alone, through a glob
 * written from the file's path, so that a `[` or `{` in that path is not read as a wildcard, and it is made only with
 * buffer days that are a whole number greater than zero and, when it has a log file, an absolute path to it, the
 * dialog saying why it is not made otherwise. Once a job has the file, the dialog warns when the user switched the
 * scheduler off that runs it.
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

	test("a file with a job comes with a warning, in the language of the UI, while the scheduler is switched off") {
		val warnings = mapOf(
			"en" to "Renewal does not run now, because the scheduler is switched off. " +
					"You can switch it on in Settings → Archiving → Scheduler.",
			"cs" to "Obnova teď neběží, protože plánovač je vypnutý. " +
					"Zapnout ho můžete v Nastavení → Archivace → Plánovač.",
			"sk" to "Obnova teraz nebeží, pretože plánovač je vypnutý. " +
					"Zapnúť ho môžete v časti Nastavenia → Archivácia → Plánovač.",
		)
		val nightly = RenewalJob(name = "nightly", globs = listOf("C:/Docs/*.pdf"))
		val offer = RenewalJobOfferState(outputFile = "C:/Docs/contract-signed.pdf")
		val locale = Locale.getDefault()
		try {
			for (withJob in listOf(offer.copy(assignedJobName = "nightly"), offer.copy(coveringJob = nightly))) {
				for ((tag, warning) in warnings) {
					for (switchedOff in listOf(true, false)) {
						runComposeUiTest {
							setContent {
								CompositionLocalProvider(LocalAppLocale provides tag) {
									RenewalJobOfferDialog(
										state = withJob.copy(schedulerSwitchedOff = switchedOff),
										onAssignExisting = {},
										onCreateNew = {},
										onDismiss = {},
									)
								}
							}
							onAllNodesWithText(warning).assertCountEquals(if (switchedOff) 1 else 0)
						}
					}
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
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
