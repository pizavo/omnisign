package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.ServiceEditState
import cz.pizavo.omnisign.ui.model.TlBuilderDialogState
import cz.pizavo.omnisign.ui.model.TlValidationError
import cz.pizavo.omnisign.ui.model.TspEditState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_close
import omnisign.composeapp.generated.resources.tlbuilder_back_to_form
import omnisign.composeapp.generated.resources.tlbuilder_register_after_compile
import omnisign.composeapp.generated.resources.tlbuilder_validation_service_status
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [TlBuilderDialog]: why Compile & Save refused the form shows in the footer beside the button, so it is
 * in view however far the form above is scrolled, and a failed compilation offers a way back to the form it kept.
 */
@OptIn(ExperimentalTestApi::class)
class TlBuilderDialogTest : FunSpec({

	test("why Compile & Save refused the form is in view with the form scrolled to its end") {
		val message = getString(Res.string.tlbuilder_validation_service_status, "Provider 4", "Service 2")
		val registerLabel = getString(Res.string.tlbuilder_register_after_compile)
		val state = tallForm().copy(error = TlValidationError.ServiceStatusRequired("Provider 4", "Service 2"))
		runComposeUiTest {
			setContent {
				TlBuilderDialog(
					state = state,
					onFieldChange = {},
					onAddTsp = {},
					onRemoveTsp = {},
					onAddService = {},
					onRemoveService = { _, _ -> },
					onCompile = {},
					onBackToForm = {},
					onDismiss = {},
				)
			}

			onNodeWithText(registerLabel).performScrollTo()
			onNodeWithText(message).assertIsDisplayed()
		}
	}

	test("a failed compilation offers Back to form beside Close, which returns to the form") {
		val backLabel = getString(Res.string.tlbuilder_back_to_form)
		val closeLabel = getString(Res.string.action_close)
		var returned = 0
		var dismissed = 0
		runComposeUiTest {
			setContent {
				TlBuilderDialog(
					state = TlBuilderDialogState.Error(
						content = ErrorMessage.Domain(LocalizableText.Literal("Write failed"), null),
						form = tallForm(),
					),
					onFieldChange = {},
					onAddTsp = {},
					onRemoveTsp = {},
					onAddService = {},
					onRemoveService = { _, _ -> },
					onCompile = {},
					onBackToForm = { returned++ },
					onDismiss = { dismissed++ },
				)
			}

			onNodeWithText(closeLabel).assertIsDisplayed()
			onNodeWithText(backLabel).performClick()
		}
		returned shouldBe 1
		dismissed shouldBe 0
	}

	test("an error that kept no form offers Close alone") {
		val backLabel = getString(Res.string.tlbuilder_back_to_form)
		val closeLabel = getString(Res.string.action_close)
		runComposeUiTest {
			setContent {
				TlBuilderDialog(
					state = TlBuilderDialogState.Error(content = ErrorMessage.CompilerUnavailable),
					onFieldChange = {},
					onAddTsp = {},
					onRemoveTsp = {},
					onAddService = {},
					onRemoveService = { _, _ -> },
					onCompile = {},
					onBackToForm = {},
					onDismiss = {},
				)
			}

			onNodeWithText(closeLabel).assertIsDisplayed()
			onNodeWithText(backLabel).assertDoesNotExist()
		}
	}
})

/**
 * A form with four providers of two services each, far taller than the dialog, so that it scrolls.
 */
private fun tallForm(): TlBuilderDialogState.Editing = TlBuilderDialogState.Editing(
	name = "Corporate list",
	territory = "CZ",
	tsps = (1..4).map { tsp ->
		TspEditState(
			name = "Provider $tsp",
			services = (1..2).map { service -> ServiceEditState(name = "Service $service") },
		)
	},
)
