package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import arrow.core.getOrElse
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedSourceId
import cz.pizavo.omnisign.domain.model.config.requiredTrustedSourceIds
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.validation.ReportExportFormat
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.toPlainText
import cz.pizavo.omnisign.domain.model.validation.json.toJsonReport
import cz.pizavo.omnisign.domain.model.validation.json.toJsonString
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import cz.pizavo.omnisign.ui.model.SignaturePanelState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel driving the Signature side panel.
 *
 * Holds the current [SignaturePanelState] and triggers validation on demand.
 * When a new document is loaded via [onDocumentChanged] the state is reset to
 * [SignaturePanelState.Idle] and a validation still running for the previous document
 * is cancelled, so that stale results are never shown.
 *
 * @param validateDocumentUseCase Use case for validating a signed PDF.
 * @param configRepository Repository for retrieving the current application configuration
 *   so that EU LOTL and custom trusted lists are applied during validation. On the JVM
 *   it loads from the local config store; on the web target the `RemoteConfigRepository`
 *   returns a sanitized view of the server's `signing.yml`.
 * @param ioDispatcher Dispatcher used for the heavy validation work. Defaults to
 *   [Dispatchers.Default]; tests should substitute a `StandardTestDispatcher`.
 * @param trustedListRefreshPort Optional refresh signal. When a refresh of a trusted
 *   source this document's active configuration needs is in flight, validation is
 *   blocked until it completes. `null` on targets without a DSS backend (web), where
 *   nothing is ever refreshing.
 */
class SignatureViewModel(
    private val validateDocumentUseCase: ValidateDocumentUseCase,
    private val configRepository: ConfigRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val trustedListRefreshPort: TrustedListRefreshPort? = null,
) : ViewModel() {

    private val _state = MutableStateFlow<SignaturePanelState>(SignaturePanelState.Idle())

    /** Observable panel state. */
    val state: StateFlow<SignaturePanelState> = _state.asStateFlow()

    /**
     * Trusted-source ids the active configuration needed when it was last read, by
     * [refreshRequiredSources] or [loadSignatures], so that [validationBlocked] only
     * reacts to refreshes that would actually contend with a validation of the
     * current selection.
     */
    private val _requiredIds = MutableStateFlow<Set<TrustedSourceId>>(emptySet())

    /** The read of the configuration [refreshRequiredSources] last started, which its next call cancels. */
    private var requiredIdsJob: Job? = null

    /**
     * `true` while a refresh of a trusted source this configuration depends on is
     * in flight (global only, or global + the active profile's lists). The verify
     * action is disabled until it clears. Always `false` when no refresh port is
     * available (web).
     */
    val validationBlocked: StateFlow<Boolean> =
        trustedListRefreshPort?.let { port ->
            combine(port.running, _requiredIds) { running, required ->
                required.isNotEmpty() && running.any { it in required }
            }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
        } ?: MutableStateFlow(false)

    /**
     * Live progress of loading the trusted lists (EU LOTL members + custom lists), driving the
     * panel's determinate bar while [validationBlocked]. Idle when no refresh port is available (web).
     */
    val trustedListLoadProgress: StateFlow<TrustedListLoadProgress> =
        trustedListRefreshPort?.trustedListLoadProgress ?: MutableStateFlow(TrustedListLoadProgress())

    init {
        refreshRequiredSources()
    }

    /**
     * Read again which trusted sources the active configuration needs, so that [validationBlocked]
     * waits for those of the settings and the profile as they are now. To be called whenever either
     * may have changed. No-op when no refresh port is available (web), where nothing is waited for.
     */
    fun refreshRequiredSources() {
        if (trustedListRefreshPort == null) return
        requiredIdsJob?.cancel()
        requiredIdsJob = viewModelScope.launch { resolveRequiredIds() }
    }

    /**
     * Resolve the active configuration and publish the trusted-source ids it
     * needs. Failures resolve to an empty set (nothing to wait for).
     */
    private suspend fun resolveRequiredIds() {
        val appConfig = configRepository.getCurrentConfig()
        val resolved = ResolvedConfig.resolve(
            global = appConfig.global,
            profile = appConfig.activeProfile?.let { appConfig.profiles[it] },
            operationOverrides = null,
        ).getOrNull()
        _requiredIds.value = resolved?.requiredTrustedSourceIds() ?: emptySet()
    }

    /** Currently loaded document, if any. */
    private var currentDocument: PdfDocumentInfo? = null

    /** The validation [loadSignatures] last started, which [onDocumentChanged] cancels. */
    private var validationJob: Job? = null

    /**
     * Return the list of [ReportExportFormat] entries that can be used for the
     * current report. Domain-level formats (TXT, JSON) are always available;
     * raw DSS XML formats are available only when the report carries them.
     */
    fun availableExportFormats(): List<ReportExportFormat> {
        val loaded = _state.value as? SignaturePanelState.Loaded ?: return emptyList()
        return ReportExportFormat.entries.filter { format ->
            val raw = format.rawReportFormat
            raw == null || loaded.report.rawReports.containsKey(raw)
        }
    }

    /**
     * Export the current [ValidationReport] in the requested [format].
     *
     * Returns the serialized string or `null` when no report is loaded or the
     * requested raw XML format is not available.
     *
     * @param dateFormat Date style of the plain-text report, the format the user chose in the
     *   app's settings. The JSON report writes ISO 8601 times and the XML reports DSS's own.
     * @param language BCP 47 tag of the language the app shows, in which the plain-text report names
     *   the days and months, or `null` for English.
     * @param render Gives the headings, labels and messages of the plain-text and JSON reports in that
     *   language, as [cz.pizavo.omnisign.ui.model.renderInAppLanguage] hands it over; by default in
     *   English. The XML reports are DSS's own, in the language the document was validated in.
     */
    fun exportReport(
        format: ReportExportFormat,
        dateFormat: DateFormat = DateFormat.SYSTEM,
        language: String? = null,
        render: (LocalizableText) -> String = LocalizableText::english,
    ): String? {
        val loaded = _state.value as? SignaturePanelState.Loaded ?: return null
        val report = loaded.report

        return when (format) {
            ReportExportFormat.TXT ->
                report.toPlainText(dateFormat = dateFormat, language = language, render = render)
            ReportExportFormat.JSON -> report.toJsonReport(render).toJsonString()
            else -> {
                val rawKey = format.rawReportFormat ?: return null
                report.rawReports[rawKey]
            }
        }
    }

    /**
     * Suggested default file name (without the format's [extension][ReportExportFormat.extension])
     * for exporting the current report in [format], derived from the validated document's name.
     * Returns `null` when no report is loaded.
     */
    fun suggestedReportFileName(format: ReportExportFormat): String? {
        val loaded = _state.value as? SignaturePanelState.Loaded ?: return null
        return format.suggestedBaseName(loaded.report.documentName)
    }

    /**
     * Notify the ViewModel that a new PDF document has been loaded (or cleared).
     *
     * Resets the panel to [SignaturePanelState.Idle] and cancels a validation still running
     * for the previous document, whose result the panel would otherwise show as the new
     * document's. Work that cannot stop midway, as a DSS validation in progress, runs on
     * until it returns, but its result is dropped.
     *
     * @param document Newly loaded document holding its in-memory bytes and name, or
     *   `null` when no document is open.
     */
    fun onDocumentChanged(document: PdfDocumentInfo?) {
        validationJob?.cancel()
        currentDocument = document
        _state.update { SignaturePanelState.Idle(hasDocument = document != null) }
    }

    /**
     * Request signature information for the currently loaded document.
     *
     * No-op when there is no document loaded or when a load is already in progress.
     *
     * When the active configuration cannot be resolved, as when the hash algorithm it selects is also disabled,
     * nothing is validated: the panel shows why as a configuration error
     * ([SignaturePanelState.Error.fromConfiguration]), as the CLI and the signing and timestamping dialogs do,
     * where a validation without the configuration would run with no trust anchors, revocation checks or policy.
     */
    fun loadSignatures() {
        val document = currentDocument ?: return
        if (_state.value is SignaturePanelState.Loading) return
        if (validationBlocked.value) return

        _state.update { SignaturePanelState.Loading }
        validationJob = viewModelScope.launch {
            val outcome: SignaturePanelState = withContext(ioDispatcher) {
                val appConfig = configRepository.getCurrentConfig()
                val resolvedConfig = ResolvedConfig.resolve(
                    global = appConfig.global,
                    profile = appConfig.activeProfile?.let { appConfig.profiles[it] },
                    operationOverrides = null,
                ).getOrElse { error ->
                    _requiredIds.value = emptySet()
                    return@withContext SignaturePanelState.Error(
                        text = error.localizableText(),
                        fromConfiguration = true,
                    )
                }
                _requiredIds.value = resolvedConfig.requiredTrustedSourceIds()
                val alertIfNotEuLotl = resolvedConfig.validation.let {
                    it.useEuLotl != false && it.alertIfNotEuLotl == true
                }
                validateDocumentUseCase(
                    ValidationParameters(
                        inputBytes = document.data,
                        inputName = document.name,
                        resolvedConfig = resolvedConfig,
                        profileName = appConfig.activeProfile,
                        rawReportFormats = RawReportFormat.entries.toSet(),
                    )
                ).fold(
                    ifLeft = { error -> SignaturePanelState.Error(text = error.localizableText()) },
                    ifRight = { report -> SignaturePanelState.Loaded(report, alertIfNotEuLotl = alertIfNotEuLotl) },
                )
            }
            _state.update { outcome }
        }
    }
}
