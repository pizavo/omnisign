package cz.pizavo.omnisign.ui.layout

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.model.ServiceEditState
import cz.pizavo.omnisign.ui.model.TlBuilderDialogState
import cz.pizavo.omnisign.ui.model.TlValidationError
import cz.pizavo.omnisign.ui.model.TspEditState
import io.kotest.core.spec.style.FunSpec
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.tlbuilder_register_after_compile
import omnisign.composeapp.generated.resources.tlbuilder_validation_service_status
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [TlBuilderDialog]: why Compile & Save refused the form shows in the footer beside the button, so it is
 * in view however far the form above is scrolled.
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
					onDismiss = {},
				)
			}

			onNodeWithText(registerLabel).performScrollTo()
			onNodeWithText(message).assertIsDisplayed()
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
