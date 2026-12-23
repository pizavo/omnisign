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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_close
import omnisign.composeapp.generated.resources.tlbuilder_back_to_form
import omnisign.composeapp.generated.resources.tlbuilder_field_certificate_path
import omnisign.composeapp.generated.resources.tlbuilder_field_country
import omnisign.composeapp.generated.resources.tlbuilder_field_electronic_address
import omnisign.composeapp.generated.resources.tlbuilder_field_info_url
import omnisign.composeapp.generated.resources.tlbuilder_field_locality
import omnisign.composeapp.generated.resources.tlbuilder_field_name
import omnisign.composeapp.generated.resources.tlbuilder_field_postal_code
import omnisign.composeapp.generated.resources.tlbuilder_field_scheme_info_uri
import omnisign.composeapp.generated.resources.tlbuilder_field_scheme_name
import omnisign.composeapp.generated.resources.tlbuilder_field_scheme_operator_name
import omnisign.composeapp.generated.resources.tlbuilder_field_service_name
import omnisign.composeapp.generated.resources.tlbuilder_field_state
import omnisign.composeapp.generated.resources.tlbuilder_field_status
import omnisign.composeapp.generated.resources.tlbuilder_field_street
import omnisign.composeapp.generated.resources.tlbuilder_field_territory
import omnisign.composeapp.generated.resources.tlbuilder_field_trade_name
import omnisign.composeapp.generated.resources.tlbuilder_field_tsp_name
import omnisign.composeapp.generated.resources.tlbuilder_field_type_identifier
import omnisign.composeapp.generated.resources.tlbuilder_register_after_compile
import omnisign.composeapp.generated.resources.tlbuilder_validation_service_status
import org.jetbrains.compose.resources.getString
import java.util.Locale

/**
 * UI tests for [TlBuilderDialog]: why Compile & Save refused the form shows in the footer beside the button, so it is
 * in view however far the form above is scrolled, and a failed compilation offers a way back to the form it kept. The
 * labels call optional only the fields a form compiles without.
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

	test("only the fields a form compiles without are labelled optional, in English, Czech and Slovak") {
		val optionalMark = Regex("""\((optional|volitelné|nepovinné|voliteľné)\)""")
		val required = listOf(
			Res.string.tlbuilder_field_name,
			Res.string.tlbuilder_field_territory,
			Res.string.tlbuilder_field_scheme_operator_name,
			Res.string.tlbuilder_field_scheme_name,
			Res.string.tlbuilder_field_scheme_info_uri,
			Res.string.tlbuilder_field_street,
			Res.string.tlbuilder_field_locality,
			Res.string.tlbuilder_field_country,
			Res.string.tlbuilder_field_electronic_address,
			Res.string.tlbuilder_field_tsp_name,
			Res.string.tlbuilder_field_info_url,
			Res.string.tlbuilder_field_service_name,
			Res.string.tlbuilder_field_type_identifier,
			Res.string.tlbuilder_field_status,
			Res.string.tlbuilder_field_certificate_path,
		)
		val optional = listOf(
			Res.string.tlbuilder_field_trade_name,
			Res.string.tlbuilder_field_state,
			Res.string.tlbuilder_field_postal_code,
		)
		val locale = Locale.getDefault()
		try {
			for (tag in listOf("en", "cs", "sk")) {
				Locale.setDefault(Locale.forLanguageTag(tag))
				required.map { getString(it) }.filter { optionalMark.containsMatchIn(it) }.shouldBeEmpty()
				optional.map { getString(it) }.filterNot { optionalMark.containsMatchIn(it) }.shouldBeEmpty()
			}
		} finally {
			Locale.setDefault(locale)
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
