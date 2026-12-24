package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.SERVICE_TYPE_HINTS
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.ServiceEditState
import cz.pizavo.omnisign.ui.model.TlBuilderDialogState
import cz.pizavo.omnisign.ui.model.TlValidationError
import cz.pizavo.omnisign.ui.model.TspEditState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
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
import omnisign.composeapp.generated.resources.tlbuilder_remove_service
import omnisign.composeapp.generated.resources.tlbuilder_remove_tsp
import omnisign.composeapp.generated.resources.tlbuilder_show_uri_hints
import omnisign.composeapp.generated.resources.tlbuilder_validation_service_status
import org.jetbrains.compose.resources.getString
import java.util.Locale

/**
 * UI tests for [TlBuilderDialog]: why Compile & Save refused the form shows in the footer beside the button, so it is
 * in view however far the form above is scrolled, and a failed compilation offers a way back to the form it kept. The
 * labels call optional only the fields a form compiles without, and the example path of a certificate is in the app's
 * language. What a provider or a service shows, such as an open list of URI hints, goes with it when another one is
 * removed.
 */
@OptIn(ExperimentalTestApi::class)
class TlBuilderDialogTest : FunSpec({

	/**
	 * Shows [form] in a dialog that applies what is entered and removes the providers and services it is asked to,
	 * runs [check], and returns the form as it is then.
	 */
	fun edit(form: TlBuilderDialogState.Editing, check: ComposeUiTest.() -> Unit): TlBuilderDialogState.Editing {
		var shown by mutableStateOf(form)
		runComposeUiTest {
			setContent {
				TlBuilderDialog(
					state = shown,
					onFieldChange = { change -> shown = change(shown) },
					onAddTsp = {},
					onRemoveTsp = { id -> shown = shown.copy(tsps = shown.tsps.filterNot { it.id == id }) },
					onAddService = {},
					onRemoveService = { id ->
						shown = shown.copy(
							tsps = shown.tsps.map { tsp -> tsp.copy(services = tsp.services.filterNot { it.id == id }) },
						)
					},
					onCompile = {},
					onBackToForm = {},
					onDismiss = {},
				)
			}
			check()
		}
		return shown
	}

	/** Clicks the [index]th of the buttons described as [description], after scrolling to it. */
	fun ComposeUiTest.clickNth(description: String, index: Int) {
		onAllNodesWithContentDescription(description)[index].performScrollTo().performClick()
		waitForIdle()
	}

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
					onRemoveService = {},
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
					onRemoveService = {},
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
					onRemoveService = {},
					onCompile = {},
					onBackToForm = {},
					onDismiss = {},
				)
			}

			onNodeWithText(closeLabel).assertIsDisplayed()
			onNodeWithText(backLabel).assertDoesNotExist()
		}
	}

	test("open URI hints go with the service they belong to when the one above is removed") {
		val hints = getString(Res.string.tlbuilder_show_uri_hints)
		val remove = getString(Res.string.tlbuilder_remove_service)
		val hint = SERVICE_TYPE_HINTS.first().uri
		val form = tallForm().let { it.copy(tsps = it.tsps.take(1)) }

		for ((opened, stillOpen) in listOf(0 to 0, 2 to 1)) {
			val edited = edit(form) {
				clickNth(hints, opened)
				onAllNodesWithText(hint).assertCountEquals(1)
				clickNth(remove, 0)
				onAllNodesWithText(hint).assertCountEquals(stillOpen)
			}

			edited.tsps.single().services shouldContainExactly form.tsps.single().services.drop(1)
		}
	}

	test("open URI hints go with the provider they belong to when the one above is removed") {
		val hints = getString(Res.string.tlbuilder_show_uri_hints)
		val remove = getString(Res.string.tlbuilder_remove_tsp)
		val hint = SERVICE_TYPE_HINTS.first().uri
		val form = tallForm().let { it.copy(tsps = it.tsps.take(2)) }

		for ((opened, stillOpen) in listOf(0 to 0, 4 to 1)) {
			val edited = edit(form) {
				clickNth(hints, opened)
				onAllNodesWithText(hint).assertCountEquals(1)
				clickNth(remove, 0)
				onAllNodesWithText(hint).assertCountEquals(stillOpen)
			}

			edited.tsps shouldContainExactly form.tsps.drop(1)
		}
	}

	test("the example path of a service's certificate is in the app's language") {
		val form = TlBuilderDialogState.Editing(tsps = listOf(TspEditState(services = listOf(ServiceEditState()))))
		val locale = Locale.getDefault()
		try {
			for ((tag, example) in listOf(
				"en" to "/path/to/certificate.pem",
				"cs" to "/cesta/k/certifikatu.pem",
				"sk" to "/cesta/k/certifikatu.pem",
			)) {
				Locale.setDefault(Locale.forLanguageTag(tag))
				val label = getString(Res.string.tlbuilder_field_certificate_path)
				edit(form) {
					onNode(hasSetTextAction() and hasText(label)).performScrollTo().performClick()
					waitForIdle()
					onNodeWithText(example).assertExists()
				}
			}
		} finally {
			Locale.setDefault(locale)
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
