package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import kotlin.uuid.Uuid

/**
 * UI state for the Trusted List builder dialog.
 *
 * The sealed interface models every phase of the builder workflow so
 * that the Compose layer can pattern-match and render the appropriate content.
 */
sealed interface TlBuilderDialogState {

	/**
	 * The dialog is closed or not yet opened.
	 */
	data object Idle : TlBuilderDialogState

	/**
	 * The builder form is active and accepting user input.
	 *
	 * @property name Unique name for the trusted list (also used as the default output file stem).
	 * @property territory ISO 3166-1 alpha-2 territory code (e.g. `CZ`, `SK`).
	 * @property schemeOperatorName Name of the entity publishing this trusted list.
	 * @property schemeOperatorAddress Postal and electronic address of that entity, required by
	 *   ETSI TS 119612 clause 5.3.5.
	 * @property schemeName Name of the scheme this list represents (clause 5.3.6).
	 * @property schemeInformationUri Where information about the scheme is published (clause 5.3.7).
	 * @property tsps Edit states of the Trust Service Providers the list will carry.
	 * @property outputDirectory Initial directory for the save dialog; the file name defaults to [name].
	 * @property registerAfterCompile Whether to register the compiled file as a custom TL source.
	 * @property error Why the last Compile & Save refused the form, or `null` when none did or the form
	 *   has changed since.
	 */
	data class Editing(
		val name: String = "",
		val territory: String = "XX",
		val schemeOperatorName: String = "",
		val schemeOperatorAddress: AddressEditState = AddressEditState(),
		val schemeName: String = "",
		val schemeInformationUri: String = "",
		val tsps: List<TspEditState> = emptyList(),
		val outputDirectory: String = "",
		val registerAfterCompile: Boolean = true,
		val error: TlValidationError? = null,
	) : TlBuilderDialogState {

		/**
		 * Whether this form is filled in as [other] is, whatever [error] either shows, whichever of the
		 * providers' cards are open and whatever ids tell the providers and services apart.
		 */
		fun contentEquals(other: Editing): Boolean = content() == other.content()

		/**
		 * This form with [error], the providers' [TspEditState.expanded] and the ids at one value each, so
		 * that two forms differ only in what the user filled in.
		 */
		private fun content(): Editing = copy(
			error = null,
			tsps = tsps.map { tsp ->
				tsp.copy(
					services = tsp.services.map { it.copy(id = Uuid.NIL) },
					expanded = true,
					id = Uuid.NIL,
				)
			},
		)
	}

	/**
	 * The trusted list is being compiled.
	 */
	data object Compiling : TlBuilderDialogState

	/**
	 * Compilation succeeded.
	 *
	 * @property outputFile Absolute path to the generated XML file.
	 * @property tlConfig The [CustomTrustedListConfig] added to the trusted lists of the section that
	 *   opened the builder, or `null` if the user opted out of registering it.
	 */
	data class Success(
		val outputFile: String,
		val tlConfig: CustomTrustedListConfig?,
	) : TlBuilderDialogState

	/**
	 * Compilation failed.
	 *
	 * @property content Locale-agnostic error data the UI resolves to display text.
	 * @property form The form as it was compiled, which
	 *   [cz.pizavo.omnisign.ui.viewmodel.TlBuilderViewModel.backToForm] returns to, so that the user
	 *   can correct it without filling it in again, or `null` when there is nothing to correct, as when
	 *   no compiler is available. It leaves out the reason an earlier Compile & Save refused the form,
	 *   which no longer applies once the form has been compiled.
	 */
	data class Error(val content: ErrorMessage, val form: Editing? = null) : TlBuilderDialogState
}

