package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.ui.model.RenewalJobOfferState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.renewaloffer_create_assign
import omnisign.composeapp.generated.resources.renewaloffer_name_label
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [RenewalJobOfferDialog]: the job that Create & assign makes names the saved file alone, through a glob
 * written from the file's path, so that a `[` or `{` in that path is not read as a wildcard.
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
})
