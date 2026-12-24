package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.port.TrustedListCompilerPort
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.ServiceEditState
import cz.pizavo.omnisign.ui.model.TlBuilderDialogState
import cz.pizavo.omnisign.ui.model.TlValidationError
import cz.pizavo.omnisign.ui.model.TspEditState
import cz.pizavo.omnisign.ui.model.isComplete
import cz.pizavo.omnisign.ui.model.toAddress
import cz.pizavo.omnisign.ui.platform.writeFailureReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/**
 * ViewModel driving the Trusted List builder dialog.
 *
 * Manages the in-memory editing state, validates the form, builds a
 * [CustomTrustedListDraft], compiles it via [TrustedListCompilerPort],
 * and hands the [CustomTrustedListConfig] it creates for registration to the function the
 * builder was opened with, which adds it to the trusted lists of the section that opened it.
 *
 * No intermediate draft persistence is performed — the entire trusted list
 * is built in memory and saved only when the user clicks "Compile & Save".
 *
 * @param compilerPort Platform-specific compiler, or `null` on platforms that
 *   cannot compile (e.g., Wasm).
 * @param ioDispatcher Dispatcher for the compilation I/O work.
 */
class TlBuilderViewModel(
	private val compilerPort: TrustedListCompilerPort? = null,
	private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

	private val _state = MutableStateFlow<TlBuilderDialogState>(TlBuilderDialogState.Idle)

	/** Observable builder dialog state. */
	val state: StateFlow<TlBuilderDialogState> = _state.asStateFlow()

	/** Adds a compiled list to the trusted lists of the section that opened the builder; see [open]. */
	private var register: (CustomTrustedListConfig) -> Unit = {}

	/**
	 * Open the builder dialog with an empty editing form.
	 *
	 * @param defaultOutputDir Optional initial directory for the save dialog.
	 * @param register Adds a compiled list to the trusted lists of the section that opened the
	 *   builder, as that section's add form does; called once, when the list compiles and the user
	 *   asked for it to be registered.
	 */
	fun open(defaultOutputDir: String = "", register: (CustomTrustedListConfig) -> Unit) {
		this.register = register
		_state.value = TlBuilderDialogState.Editing(
			outputDirectory = defaultOutputDir,
		)
	}

	/**
	 * Apply a field-level transform to the current [TlBuilderDialogState.Editing] state.
	 *
	 * A change to the form clears the reason the last Compile & Save refused it, which may no longer
	 * apply. Opening or closing a provider's card changes nothing the user filled in and keeps it, as
	 * the user may be looking for the field it names.
	 *
	 * @param transform Function receiving the current editing state and returning the updated one.
	 */
	fun updateState(transform: (TlBuilderDialogState.Editing) -> TlBuilderDialogState.Editing) {
		_state.update { current ->
			if (current is TlBuilderDialogState.Editing) {
				val updated = transform(current)
				if (updated.contentEquals(current)) updated else updated.copy(error = null)
			} else {
				current
			}
		}
	}

	/**
	 * Append a new empty [TspEditState] to the TSP list.
	 */
	fun addTsp() {
		updateState { it.copy(tsps = it.tsps + TspEditState()) }
	}

	/**
	 * Remove the TSP whose [TspEditState.id] is [id] from the list, if it is still there.
	 */
	fun removeTsp(id: Uuid) {
		updateState { editing -> editing.copy(tsps = editing.tsps.filterNot { it.id == id }) }
	}

	/**
	 * Append a new empty [ServiceEditState] to the TSP at [tspIndex].
	 */
	fun addService(tspIndex: Int) {
		updateState { editing ->
			editing.copy(
				tsps = editing.tsps.mapIndexed { i, tsp ->
					if (i == tspIndex) tsp.copy(services = tsp.services + ServiceEditState())
					else tsp
				}
			)
		}
	}

	/**
	 * Remove the service whose [ServiceEditState.id] is [id] from the TSP that has it, if it is still there.
	 */
	fun removeService(id: Uuid) {
		updateState { editing ->
			editing.copy(
				tsps = editing.tsps.map { tsp -> tsp.copy(services = tsp.services.filterNot { it.id == id }) }
			)
		}
	}

	/**
	 * Compile the trusted list into the file [chooseDestination] asks the user for. The form is
	 * checked first, as [compile] checks it, so a form that cannot be compiled says why without the
	 * user going through the save dialog: [chooseDestination] is called only once the form is
	 * complete and a compiler is bound, and when it returns `null`, because the user cancelled, the
	 * form stays as it was.
	 *
	 * @param chooseDestination Asks the user where to save the compiled XML and returns the
	 *   absolute path, or `null` when they cancel.
	 */
	fun compileToChosenFile(chooseDestination: suspend () -> String?) {
		val editing = _state.value as? TlBuilderDialogState.Editing ?: return
		if (compilerFor(editing) == null) return
		viewModelScope.launch {
			chooseDestination()?.let { compile(it) }
		}
	}

	/**
	 * Validate the current form, compile the trusted list to XML at [outputPath] (chosen via
	 * the native save dialog), and transition to [TlBuilderDialogState.Success] or
	 * [TlBuilderDialogState.Error], which keeps the form as it was for [backToForm] to return to,
	 * less the reason an earlier Compile & Save refused it, which no longer applies once the form
	 * passes validation.
	 *
	 * A list to be registered takes as its source the URI the compiler returns for the written
	 * file, which DSS can load whatever the platform's path syntax, and is handed to the function
	 * the builder was opened with before the dialog reports it registered.
	 *
	 * @param outputPath Absolute destination path for the compiled trusted-list XML.
	 */
	fun compile(outputPath: String) {
		val editing = _state.value as? TlBuilderDialogState.Editing ?: return
		val compiler = compilerFor(editing) ?: return

		_state.value = TlBuilderDialogState.Compiling
		val draft = toDraft(editing)
		val registerList = register

		viewModelScope.launch {
			withContext(ioDispatcher) {
				compiler.compileTo(draft, outputPath)
			}.fold(
				ifLeft = { opError ->
					_state.value = TlBuilderDialogState.Error(
						content = ErrorMessage.Domain(textOf(opError, draft.name, outputPath), opError.details),
						form = editing.copy(error = null),
					)
				},
				ifRight = { sourceUri ->
					val tlConfig = if (editing.registerAfterCompile) {
						CustomTrustedListConfig(
							name = editing.name.trim(),
							source = sourceUri,
						)
					} else {
						null
					}
					tlConfig?.let(registerList)
					_state.value = TlBuilderDialogState.Success(
						outputFile = outputPath,
						tlConfig = tlConfig,
					)
				},
			)
		}
	}

	/**
	 * What to say of [error], which kept the list [name] from being compiled into the file at [outputPath]:
	 * the error's own text or, for a list that compiled but could not be written, why not, in the words the
	 * app has for every other document it saves ([writeFailureReason]). A JVM error in the write keeps the
	 * error's own text, which names it.
	 */
	private suspend fun textOf(error: OperationError, name: String, outputPath: String): LocalizableText {
		val failure = (error as? ConfigurationError.SaveFailed)?.cause as? Exception ?: return error.localizableText()
		return ConfigurationError.trustedListWriteFailed(name, outputPath, failure.writeFailureReason()).text
	}

	/**
	 * Reset the dialog to [TlBuilderDialogState.Idle] and forget the function it was opened with.
	 */
	fun dismiss() {
		register = {}
		_state.value = TlBuilderDialogState.Idle
	}

	/**
	 * Return from a failed compilation to the form as it was compiled, so that the user can correct
	 * what failed, such as a mistyped certificate path or an output file that cannot be written, and
	 * compile again. No-op unless the dialog shows a [TlBuilderDialogState.Error] that kept the form.
	 */
	fun backToForm() {
		_state.update { current -> (current as? TlBuilderDialogState.Error)?.form ?: current }
	}

	/**
	 * The compiler to compile [editing] with, or `null` once the dialog shows why the form cannot be
	 * compiled: its first [TlValidationError], or [ErrorMessage.CompilerUnavailable] when no compiler
	 * is bound.
	 */
	private fun compilerFor(editing: TlBuilderDialogState.Editing): TrustedListCompilerPort? {
		val error = validate(editing)
		if (error != null) {
			_state.value = editing.copy(error = error)
			return null
		}
		if (compilerPort == null) {
			_state.value = TlBuilderDialogState.Error(content = ErrorMessage.CompilerUnavailable)
		}
		return compilerPort
	}

	/**
	 * Validate the editing state and return the first [TlValidationError], or `null` if valid.
	 */
	private fun validate(editing: TlBuilderDialogState.Editing): TlValidationError? {
		if (editing.name.isBlank()) return TlValidationError.NameRequired
		if (editing.territory.isBlank()) return TlValidationError.TerritoryRequired
		if (editing.schemeOperatorName.isBlank()) return TlValidationError.SchemeOperatorRequired
		if (editing.schemeName.isBlank()) return TlValidationError.SchemeNameRequired
		if (editing.schemeInformationUri.isBlank()) return TlValidationError.SchemeInformationUriRequired
		if (!editing.schemeOperatorAddress.isComplete()) return TlValidationError.SchemeOperatorAddressRequired
		if (editing.tsps.isEmpty()) return TlValidationError.TspRequired

		editing.tsps.forEachIndexed { tspIdx, tsp ->
			if (tsp.name.isBlank()) return TlValidationError.TspNameRequired(tspIdx + 1)
			if (tsp.infoUrl.isBlank()) return TlValidationError.TspInfoUrlRequired(tsp.name)
			if (!tsp.address.isComplete()) return TlValidationError.TspAddressRequired(tsp.name)
			if (tsp.services.isEmpty()) return TlValidationError.TspServiceRequired(tsp.name)

			tsp.services.forEachIndexed { svcIdx, svc ->
				if (svc.name.isBlank()) return TlValidationError.ServiceNameRequired(tsp.name, svcIdx + 1)
				if (svc.typeIdentifier.isBlank()) return TlValidationError.ServiceTypeRequired(tsp.name, svc.name)
				if (svc.status.isBlank()) return TlValidationError.ServiceStatusRequired(tsp.name, svc.name)
				if (svc.certificatePath.isBlank()) return TlValidationError.ServiceCertRequired(tsp.name, svc.name)
			}
		}

		return null
	}

	/**
	 * Convert the editing state into a [CustomTrustedListDraft] suitable for the compiler.
	 */
	private fun toDraft(editing: TlBuilderDialogState.Editing): CustomTrustedListDraft =
		CustomTrustedListDraft(
			name = editing.name.trim(),
			territory = editing.territory.trim().uppercase(),
			schemeOperatorName = editing.schemeOperatorName.trim(),
			schemeOperatorAddress = editing.schemeOperatorAddress.toAddress(),
			schemeName = editing.schemeName.trim(),
			schemeInformationUri = editing.schemeInformationUri.trim(),
			trustServiceProviders = editing.tsps.map { tsp ->
				TrustServiceProviderDraft(
					name = tsp.name.trim(),
					tradeName = tsp.tradeName.trim().ifBlank { null },
					address = tsp.address.toAddress(),
					infoUrl = tsp.infoUrl.trim(),
					services = tsp.services.map { svc ->
						TrustServiceDraft(
							name = svc.name.trim(),
							typeIdentifier = svc.typeIdentifier.trim(),
							status = svc.status.trim(),
							certificatePath = svc.certificatePath.trim(),
						)
					}
				)
			}
		)
}


