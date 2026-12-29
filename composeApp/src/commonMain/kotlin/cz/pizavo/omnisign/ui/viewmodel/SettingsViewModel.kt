package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import arrow.core.Either
import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.port.ConfigArchivePort
import cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort
import cz.pizavo.omnisign.domain.port.RenewalActivityProbe
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.ProxyEditState
import cz.pizavo.omnisign.ui.model.SettingsError
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import cz.pizavo.omnisign.ui.platform.ReadOutcome
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import cz.pizavo.omnisign.ui.platform.loadUseNativeTitleBar
import cz.pizavo.omnisign.ui.platform.saveUseNativeTitleBar
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Instant

/**
 * ViewModel managing the global configuration settings dialog state.
 *
 * Loads the current [GlobalConfig] via [GetConfigUseCase], exposes it as a
 * [GlobalConfigEditState] for two-way binding, and persists changes via
 * [SetGlobalConfigUseCase]. Renewal jobs are loaded from [cz.pizavo.omnisign.domain.model.config.AppConfig.renewalJobs]
 * and saved back via [ConfigRepository] alongside the global config.
 *
 * When a [SchedulerPort] is available, the OS-level renewal scheduler is
 * automatically installed or removed on save, and when a configuration archive is
 * imported, depending on whether renewal jobs are configured and an executable path
 * is available (auto-detected or manual). A scheduler job the user switched off with the tools
 * of their system stays off through all of this, until they ask for it to be switched on with
 * [GlobalConfigEditState.schedulerSwitchOn].
 *
 * @param getConfigUseCase Use-case for reading the current application configuration.
 * @param setGlobalConfigUseCase Use-case for updating and persisting the global configuration.
 * @param configRepository Repository for persisting renewal jobs at the [cz.pizavo.omnisign.domain.model.config.AppConfig] level.
 * @param credentialStore Optional OS credential store for persisting TSA passwords.
 * @param schedulerPort Optional scheduler port for managing the OS-level daily renewal job.
 * @param autoDetectedExecutablePath Auto-detected absolute path of the running executable.
 *   When available, the executable path field is hidden from the user and this value is used
 *   automatically. `null` when auto-detection is unavailable (e.g. `java -jar` or Wasm),
 *   in which case a manual text field is shown as a fallback.
 * @param isLinuxDesktop Whether the application is running on JVM Linux desktop. When `true`,
 *   the Appearance > Window section is shown in the settings dialog and the native title bar
 *   preference is loaded/saved via [loadUseNativeTitleBar]/[saveUseNativeTitleBar].
 * @param ioDispatcher Dispatcher for blocking calls: scheduler processes, and the credential store,
 *   which can block until the user answers the keyring's unlock prompt.
 * @param trustedListRefreshPort Optional trusted-list refresh backend. Drives the
 *   "Refresh now" control, the last-refreshed indicator and the lists it could not download.
 *   `null` on targets without a DSS backend (web).
 * @param configArchive Optional full-configuration archive port backing the Backup
 *   (export / import) settings section: on the desktop it exports and imports local archives, on
 *   the web it downloads the server's configuration and refuses an import. `null` where neither is
 *   bound, which hides the section.
 * @param trustStore Optional trust store backing the Trusted Certificates section: the desktop's
 *   own, or on the web the server's, read through a read-only remote store. `null` where neither is
 *   bound, and the section then renders unavailable.
 * @param renewalRunRecordStore Optional store of the record the last batch-renewal run left, read on
 *   load to show that run's outcome. `null` on targets that never run batch renewal (web).
 * @param renewalActivityProbe Optional probe telling whether a renewal run is executing right now, so
 *   that a run marker left in the record can be reported as interrupted rather than as still in
 *   progress. `null` on targets that never run batch renewal (web).
 * @param policyAlgorithmDates Optional reader of the algorithms a validation policy lets expire, behind
 *   [readExpiringAlgorithms]. `null` on targets without a DSS backend (web).
 */
class SettingsViewModel(
    private val getConfigUseCase: GetConfigUseCase,
    private val setGlobalConfigUseCase: SetGlobalConfigUseCase,
    private val configRepository: ConfigRepository? = null,
    private val credentialStore: CredentialStore? = null,
    private val schedulerPort: SchedulerPort? = null,
    private val autoDetectedExecutablePath: String? = null,
    private val isLinuxDesktop: Boolean = false,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val trustedListRefreshPort: TrustedListRefreshPort? = null,
    private val configArchive: ConfigArchivePort? = null,
    private val trustStore: TrustStore? = null,
    private val renewalRunRecordStore: RenewalRunRecordStore? = null,
    private val renewalActivityProbe: RenewalActivityProbe? = null,
    private val policyAlgorithmDates: PolicyAlgorithmDatesPort? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(blankEditState())

    private val _initialState = MutableStateFlow<GlobalConfigEditState?>(null)

    /**
     * The run of [load] in flight, cancelled when [load] starts again, so that an older read cannot
     * replace a newer one. It also marks the dialog session: what a save or a staged certificate
     * brings reaches the form only while the session it started in lasts, as [updateStateWithin]
     * checks. [load] starts a new session, and an import ends the current one as soon as it puts the
     * form aside, leaving `null` until the reload that follows the import starts the next one.
     */
    private var loadJob: Job? = null

    /** The run of [save] started last, which [load] waits for, so that it reads what the save wrote. */
    private var saveJob: Job? = null

    /** Observable global config edit state. */
    val state: StateFlow<GlobalConfigEditState> = _state.asStateFlow()

    /**
     * Whether Save has something to do: the current edit state differs from the state last loaded
     * or saved, ignoring transient UI fields, or the OS scheduler job is missing where Save
     * registers it, or there where Save removes it, as
     * [GlobalConfigEditState.schedulerInstallPending] tells.
     *
     * Returns `false` until [load] completes successfully.
     */
    val hasChanges: StateFlow<Boolean> = combine(_state, _initialState) { current, initial ->
        initial != null && (current.schedulerInstallPending || !current.contentEquals(initial))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Whether the edit state holds the configuration as it was last loaded or saved: `false` from the
     * moment [load] starts until it completes, and for good when it fails. The settings dialog keeps
     * the form view-only while it is `false`, so that nothing typed into it is lost to the values [load]
     * brings.
     */
    val loaded: StateFlow<Boolean> = _initialState.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * `true` while any trusted-list refresh is in flight. Drives the Settings
     * refresh control: clickable button when `false`, spinner when `true`.
     */
    val trustedListRefreshing: StateFlow<Boolean> =
        trustedListRefreshPort?.running
            ?.map { it.isNotEmpty() }
            ?.stateIn(viewModelScope, SharingStarted.Eagerly, false)
            ?: MutableStateFlow(false)

    /** When the trusted lists were last refreshed, or `null` if never this process. */
    val trustedListLastRefreshAt: StateFlow<Instant?> =
        trustedListRefreshPort?.lastRefreshAt ?: MutableStateFlow<Instant?>(null)

    /**
     * The hosts of the trusted lists that the last refresh of their source could not download though
     * it refreshed the source, such as member-state lists of the EU LOTL, which Settings names beside
     * the last refresh. Empty when there are none or no refresh backend is available (web).
     */
    val trustedListsNotDownloaded: StateFlow<List<String>> =
        trustedListRefreshPort?.undownloadedLists ?: MutableStateFlow(emptyList())

    /**
     * The warnings about the trusted lists that the last refresh of their source downloaded but could not
     * use though it refreshed the source, such as member-state lists of the EU LOTL whose signature could
     * not be verified, which Settings shows beside the last refresh. Empty when there are none or no
     * refresh backend is available (web).
     */
    val trustedListsNotUsable: StateFlow<List<LocalizableText>> =
        trustedListRefreshPort?.unusableLists ?: MutableStateFlow(emptyList())

    /**
     * Live progress of loading the trusted lists (EU LOTL members + custom lists), driving the
     * determinate refresh bar in Settings. Idle when no refresh backend is available (web).
     */
    val trustedListLoadProgress: StateFlow<TrustedListLoadProgress> =
        trustedListRefreshPort?.trustedListLoadProgress ?: MutableStateFlow(TrustedListLoadProgress())

    /**
     * Trigger an immediate trusted-list refresh. No-op when no refresh backend is
     * available (web) or a refresh is already running.
     */
    fun refreshTrustedListsNow() {
        val port = trustedListRefreshPort ?: return
        if (trustedListRefreshing.value) return
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) { port.refreshNow() }
            } catch (e: Exception) {
                _state.update { it.copy(error = SettingsError.RefreshFailed(e.message ?: e::class.simpleName.orEmpty())) }
            }
        }
    }

    /**
     * Load the current global configuration from the config store and populate
     * the edit state. Call this when the settings dialog is opened.
     *
     * The edit state starts over at once, from [blankEditState], so the edits of a dialog closed
     * without saving are gone, and until the configuration is read, as [loaded] tells, [hasChanges]
     * stays `false`, with nothing for Save to write. A load still running is cancelled, so that its
     * older read cannot replace this one's. A save still running, as when the dialog was closed
     * while it saved, is waited for, so that the configuration read is the one it wrote; it leaves
     * the form alone, as [save] tells.
     *
     * When renewal jobs and an executable path for the OS scheduler are configured but the scheduler
     * job is not registered, as after a save that failed to register it in a dialog since closed,
     * the job is marked as [GlobalConfigEditState.schedulerInstallPending], so Save is enabled to
     * register it. It is not marked where the OS scheduler cannot register the job at all, as on
     * Linux without a systemd user instance, since no save could register it there. Whether a
     * registered job stops running while the user is logged out is read too, as
     * [GlobalConfigEditState.schedulerNeedsLingering] tells.
     */
    fun load() {
        loadShowing(shownError = null)
    }

    /**
     * Put the form aside until the configuration is read again: the dialog session ends, whether its
     * load is still running, which is cancelled, or has finished, so that a save or a staged
     * certificate started in it leaves the form alone, and the edit state starts over from
     * [blankEditState] with no baseline, so that the form is view-only and Save has nothing to
     * write, as [loaded] tells.
     */
    private fun clearForm() {
        loadJob?.cancel()
        loadJob = null
        _initialState.value = null
        _state.value = blankEditState()
    }

    /**
     * Run [load], showing [shownError] in the form it reads, as the reason an import did not register
     * the OS scheduler job, the OS scheduler having failed or the archive's run time or log file being
     * one a save refuses, or did not remove it, unless the configuration cannot be read, which shows its
     * own error. A job that was not removed enables Save to try again, as one that is missing does.
     */
    private fun loadShowing(shownError: SettingsError?) {
        clearForm()
        val runningSave = saveJob
        loadJob = viewModelScope.launch {
            runningSave?.join()
            getConfigUseCase().fold(
                ifLeft = { error ->
                    _state.update { it.copy(error = SettingsError.Domain(error.localizableText())) }
                },
                ifRight = { appConfig ->
                    val hasStored = withContext(ioDispatcher) { hasStoredTsaPassword(appConfig.global) }
                    val hasStoredProxy = withContext(ioDispatcher) { hasStoredProxyPassword(appConfig.global) }
                    val schedulerStatus = withContext(ioDispatcher) { schedulerStatus() }
                    val needsLingering = schedulerNeedsLingering(schedulerStatus)
                    val runRecord = withContext(ioDispatcher) {
                        try { renewalRunRecordStore?.load() } catch (_: Exception) { null }
                    }
                    val runInFlight = withContext(ioDispatcher) {
                        runRecord?.runStartedAt != null && renewalActivityProbe?.isRunInFlight() == true
                    }
                    val listedCerts = trustStore?.list(TrustScope.Global)
                    val editState = GlobalConfigEditState.from(
                        config = appConfig.global,
                        hasStoredPassword = hasStored,
                        hasStoredProxyPassword = hasStoredProxy,
                        renewalJobs = appConfig.renewalJobs,
                        availableProfiles = appConfig.profiles.keys.sorted(),
                        activeProfile = appConfig.activeProfile,
                        schedulerConfig = appConfig.schedulerConfig,
                        schedulerStatus = schedulerStatus,
                        schedulerAutoDetectedPath = autoDetectedExecutablePath,
                        trustedCertificates = listedCerts?.getOrNull().orEmpty(),
                    ).let {
                        val missing = !schedulerStatus.isSetUp && it.renewalJobs.isNotEmpty() &&
                                it.effectiveSchedulerExecutablePath != null
                        it.copy(
                            trustedCertsAvailable = trustStore != null,
                            trustedCertsReadError = listedCerts?.leftOrNull()?.localizableText(),
                            renewalRunRecord = runRecord,
                            renewalRunInFlight = runInFlight,
                            schedulerInstallPending =
                                (missing || shownError is SettingsError.SchedulerRemovalFailed) && schedulerAvailable(),
                            schedulerNeedsLingering = needsLingering,
                        )
                    }.let {
                        if (isLinuxDesktop) it.copy(
                            useNativeTitleBar = loadUseNativeTitleBar() ?: false,
                            showNativeTitleBarOption = true,
                        ) else it
                    }.copy(error = shownError)
                    _state.value = editState
                    _initialState.value = editState
                },
            )
        }
    }

    /**
     * The edit state shown before [load] has read the configuration: every field at its default but
     * the ones the platform decides, whether trusted certificates can be managed here and whether the
     * title bar option is offered, so that the dialog keeps its sections while the configuration is
     * read.
     */
    private fun blankEditState(): GlobalConfigEditState = GlobalConfigEditState(
        trustedCertsAvailable = trustStore != null,
        showNativeTitleBarOption = isLinuxDesktop,
    )

    /**
     * Apply a field-level transformation to the current [GlobalConfigEditState].
     *
     * @param transform Function that receives the current edit state and returns the updated one.
     */
    fun updateState(transform: (GlobalConfigEditState) -> GlobalConfigEditState) {
        _state.update { transform(it) }
    }

    /**
     * Parse and stage a global-scope trusted-certificate addition (committed on [save]).
     *
     * The certificate is parsed via [cz.pizavo.omnisign.domain.repository.TrustStore.inspect] so the
     * staged row can show its subject and expiry. If its fingerprint is already trusted in the global
     * scope (in the baseline minus pending removals, or already staged), nothing is staged and an
     * "already trusted" message is surfaced via [GlobalConfigEditState.trustedCertAddError]. A parse
     * failure surfaces the same way. A no-op when no trust store backend is present. A certificate
     * still being read when [load] runs again, as when the dialog is opened again or an archive is
     * imported, is not staged, nor its failure shown.
     *
     * @param bytes Raw certificate file content (PEM or DER).
     * @param type Trust role to grant when applied.
     * @param source Path the certificate was read from, recorded as provenance on save.
     */
    fun stageGlobalTrustedCert(bytes: ByteArray, type: TrustedCertificateType, source: String) {
        val store = trustStore ?: return
        val session = loadJob
        viewModelScope.launch {
            withContext(ioDispatcher) { store.inspect(bytes) }.fold(
                ifLeft = { error ->
                    updateStateWithin(session) {
                        it.copy(trustedCertAddError = TrustedCertAddError.Domain(error.localizableText()))
                    }
                },
                ifRight = { parsed ->
                    updateStateWithin(session) { current ->
                        val trustedFingerprints = current.trustedCertificates
                            .filter { it.fingerprint !in current.pendingTrustedCertRemovals }
                            .map { it.fingerprint } +
                            current.pendingTrustedCertAdds.map { it.fingerprint }
                        if (parsed.fingerprint in trustedFingerprints) {
                            current.copy(trustedCertAddError = TrustedCertAddError.AlreadyTrusted)
                        } else {
                            current.copy(
                                pendingTrustedCertAdds = current.pendingTrustedCertAdds + PendingTrustedCert(
                                    source = source,
                                    type = type,
                                    bytes = bytes,
                                    fingerprint = parsed.fingerprint,
                                    subjectDN = parsed.subjectDN,
                                    notAfter = parsed.notAfter,
                                ),
                                trustedCertAddError = null,
                            )
                        }
                    }
                },
            )
        }
    }

    /**
     * Persist the current edit state as the global configuration.
     *
     * Nothing happens while a save is already running, nor before [load] has read the configuration,
     * so that the blank form shown until then is never written. A field whose value is out of its
     * range, as [GlobalConfigEditState.invalidFieldError] names it, becomes the error and nothing is
     * saved, and so does a TSA or proxy password to store when the [credentialStore] keeps passwords in
     * memory only, as the configuration would then name a password that is gone once the application
     * closes.
     *
     * Otherwise [SetGlobalConfigUseCase.check] is asked whether the settings can be saved, so that
     * settings that are refused, or a configuration that cannot be read, leave no password behind.
     * Then a newly entered TSA password and a proxy password are stored in the OS credential store,
     * both or neither where that is possible, as [storePasswords] tells, which can wait for the
     * keyring to be unlocked. The configuration is then read again, so that what the CLI or another
     * instance of the application saved while the dialog was open, that wait included, is kept: the
     * [GlobalConfigEditState] is applied to the global configuration as it is saved through
     * [SetGlobalConfigUseCase], keeping what the dialog does not show, and the renewal jobs and
     * scheduler settings are saved after it. A password the store does not keep becomes the error and
     * nothing is saved, so the configuration never names a password that is not there; a failed read,
     * or a failed write of either part, becomes the error too, and the scheduler is then left as it
     * was. A password stored before such a failure stays in the form, and the next save stores it
     * again.
     *
     * When [load] runs again while the save runs, as when the dialog is opened again or an archive is
     * imported, the save still writes everything, the OS scheduler job and the staged certificate
     * changes included, its failures too, but leaves the form [load] reads alone: [load] waits for
     * the save and reads what it wrote.
     *
     * @param onSuccess Callback invoked once the configuration, the OS scheduler job and the staged
     *   certificate changes are all saved, so the caller can dismiss the dialog. It is not invoked
     *   when any of them failed, nor when the form was edited while the save ran, nor when [load] ran
     *   again meanwhile, as when the dialog was opened again, which then stays open.
     */
    fun save(onSuccess: () -> Unit = {}) {
        val current = _state.value
        if (current.saving || _initialState.value == null) return
        val refusal = current.invalidFieldError
            ?: SettingsError.TsaPasswordNotKept.takeIf {
                current.storesTimestampPassword && credentialStore?.isPersistent == false
            }
            ?: SettingsError.ProxyPasswordNotKept.takeIf {
                current.proxy.storesPassword && credentialStore?.isPersistent == false
            }
        refusal?.let { error ->
            _state.update { it.copy(error = error) }
            return
        }
        _state.update { it.copy(saving = true, error = null) }
        val session = loadJob
        saveJob = viewModelScope.launch {
            setGlobalConfigUseCase.check { current.appliedTo(this) }
                .mapLeft { SettingsError.Domain(it.localizableText()) }
                .flatMap { withContext(ioDispatcher) { storePasswords(current) } }
                .flatMap {
                    setGlobalConfigUseCase { current.appliedTo(this) }
                        .flatMap { saveAppLevelConfig(current) }
                        .mapLeft { SettingsError.Domain(it.localizableText()) }
                }
                .fold(
                    ifLeft = { error -> updateStateWithin(session) { it.copy(saving = false, error = error) } },
                    ifRight = { finishSave(current, session, onSuccess) },
                )
        }
    }

    /**
     * Finish a save of [saved], the edit state as it was when Save was clicked, once the
     * configuration is written: sync the OS scheduler, apply the staged certificate changes, and
     * make [saved] the new baseline, with a TSA password the credential store now keeps cleared from
     * it and from the form, unless the form's password was changed meanwhile. Both take the timestamp
     * server the save wrote as [GlobalConfigEditState.loadedTimestampServer], and whether the store
     * holds a password under its key as [GlobalConfigEditState.hasStoredPassword], and the proxy
     * fields take the proxy and its password the same way ([ProxyEditState.savedAs]). Edits made
     * while the save ran stay in the form, unsaved, and keep the dialog open, so they are neither
     * lost nor taken for saved. A scheduler job that could not be registered or removed is marked as
     * [GlobalConfigEditState.schedulerInstallPending] in the form, also when the certificate changes
     * fail too, which keeps Save enabled to try again, unless the OS scheduler cannot register the
     * job at all, as on Linux without a systemd user instance. A changed choice of the title bar that
     * cannot be saved stays unsaved in the form too, and is the error unless the scheduler gave one.
     * Whether the job, once registered, stops running while the user is logged out is read again, as
     * [GlobalConfigEditState.schedulerNeedsLingering] tells. A request to switch the job on is done with
     * once the job is no longer switched off, and stays in the form, unsaved, while it still is. A
     * request to follow the validation policy is done with too, and the form then holds the algorithm
     * settings the save left. When [session] has ended since, as [updateStateWithin] tells, the form,
     * its baseline and [onSuccess] are left alone, as [save] tells.
     */
    private suspend fun finishSave(saved: GlobalConfigEditState, session: Job?, onSuccess: () -> Unit) {
        val (schedulerError, schedulerStatus) = withContext(ioDispatcher) {
            val err = syncScheduler(saved)
            err to schedulerStatus()
        }
        val stillSwitchedOff = schedulerStatus == SchedulerStatus.SWITCHED_OFF
        val needsLingering = schedulerNeedsLingering(schedulerStatus)
        val titleBarBefore = _initialState.value?.useNativeTitleBar ?: saved.useNativeTitleBar
        val titleBarSaved = !isLinuxDesktop || saveUseNativeTitleBar(saved.useNativeTitleBar) ||
            saved.useNativeTitleBar == titleBarBefore
        val error = schedulerError ?: SettingsError.TitleBarNotSaved.takeUnless { titleBarSaved }

        val store = trustStore
        val certError = store?.let {
            withContext(ioDispatcher) {
                applyStagedTrustedCertChanges(
                    store = it,
                    scope = TrustScope.Global,
                    removals = saved.pendingTrustedCertRemovals,
                    additions = saved.pendingTrustedCertAdds,
                )
            }
        }
        val schedulerInstallPending = schedulerError != null && schedulerAvailable()
        if (certError != null) {
            updateStateWithin(session) {
                it.copy(
                    saving = false,
                    error = SettingsError.Domain(certError.localizableText()),
                    schedulerStatus = schedulerStatus,
                    schedulerSwitchOn = it.schedulerSwitchOn && stillSwitchedOff,
                    schedulerInstallPending = schedulerInstallPending,
                    schedulerNeedsLingering = needsLingering,
                )
            }
            return
        }

        val listedCerts = store?.let { withContext(ioDispatcher) { it.list(TrustScope.Global) } }
        val newBaseline = listedCerts?.getOrNull().orEmpty()
        val certsReadError = listedCerts?.leftOrNull()?.localizableText()
        val passwordKept = credentialStore != null && saved.storesTimestampPassword
        val passwordStored = if (saved.storesTimestampPassword) passwordKept else saved.keepsStoredPassword
        val savedServer = saved.savedTimestampServer
        val proxyPasswordKept = credentialStore != null && saved.proxy.storesPassword
        val baseline = saved.copy(
            saving = false,
            error = error,
            useNativeTitleBar = if (titleBarSaved) saved.useNativeTitleBar else titleBarBefore,
            schedulerStatus = schedulerStatus,
            schedulerSwitchOn = false,
            schedulerNeedsLingering = needsLingering,
            hasStoredPassword = passwordStored,
            loadedTimestampServer = savedServer,
            proxy = saved.proxy.savedAs(saved.proxy, proxyPasswordKept),
            trustedCertificates = newBaseline,
            trustedCertsReadError = certsReadError,
            pendingTrustedCertAdds = emptyList(),
            pendingTrustedCertRemovals = emptySet(),
            trustedCertAddError = null,
        ).withAlgorithmConstraintsSavedAs(saved)
            .let { if (passwordKept) it.copy(timestampPassword = Sensitive("")) else it }
        val stillOpen = updateStateWithin(session) { live ->
            live.copy(
                saving = false,
                error = error,
                schedulerStatus = schedulerStatus,
                schedulerSwitchOn = live.schedulerSwitchOn && stillSwitchedOff,
                schedulerInstallPending = schedulerInstallPending,
                schedulerNeedsLingering = needsLingering,
                hasStoredPassword = passwordStored,
                loadedTimestampServer = savedServer,
                proxy = live.proxy.savedAs(saved.proxy, proxyPasswordKept),
                trustedCertificates = newBaseline,
                trustedCertsReadError = certsReadError,
                pendingTrustedCertAdds = live.pendingTrustedCertAdds - saved.pendingTrustedCertAdds.toSet(),
                pendingTrustedCertRemovals = live.pendingTrustedCertRemovals - saved.pendingTrustedCertRemovals,
                trustedCertAddError = null,
            ).withAlgorithmConstraintsSavedAs(saved).let {
                if (passwordKept && it.timestampUsername == saved.timestampUsername) {
                    it.copy(
                        timestampPassword = it.timestampPassword.takeUnless { password ->
                            password == saved.timestampPassword
                        } ?: Sensitive(""),
                    )
                } else {
                    it
                }
            }
        }
        if (!stillOpen) return
        _initialState.value = baseline
        if (schedulerError == null && _state.value.contentEquals(baseline)) onSuccess()
    }

    /**
     * Apply [transform] to the edit state, unless [session], the run of [load] that read the form a
     * save or a staged certificate started from, has ended since: [load] ran again, as when the
     * dialog was opened again, or an import put the form aside. What they bring after that stays out
     * of the form.
     *
     * @return Whether the edit state was updated.
     */
    private fun updateStateWithin(
        session: Job?,
        transform: (GlobalConfigEditState) -> GlobalConfigEditState,
    ): Boolean {
        if (loadJob !== session) return false
        _state.update(transform)
        return true
    }

    /**
     * Check whether a TSA password is stored under the credential key of [config]'s timestamp server,
     * provided the key belongs to that server ([TimestampServerConfig.ownCredentialKey]).
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     */
    private fun hasStoredTsaPassword(config: GlobalConfig): Boolean {
        val key = config.timestampServer?.ownCredentialKey() ?: return false
        return credentialStore?.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key) != null
    }

    /**
     * Check whether a proxy password is stored under the credential key of [config]'s proxy, provided the
     * key belongs to that proxy and its username ([HttpProxyConfig.ownCredentialKey]).
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     */
    private fun hasStoredProxyPassword(config: GlobalConfig): Boolean {
        val key = config.proxy?.ownCredentialKey() ?: return false
        return credentialStore?.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, key) != null
    }

    /**
     * Store the TSA password and then the proxy password that a save of [editState] stores, both or
     * neither where that is possible: when the credential store keeps the first one but not the second,
     * the first one is taken back ([takeBackTsaPassword]), and the error tells whether that worked.
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     *
     * @return `Unit` when there was nothing to store or the store kept every password, otherwise the
     *   error to show.
     */
    private fun storePasswords(editState: GlobalConfigEditState): Either<SettingsError, Unit> {
        val storesBoth = editState.storesTimestampPassword && editState.proxy.storesPassword
        val replaced = if (storesBoth) {
            credentialStore?.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, editState.newPasswordKey)
        } else {
            null
        }
        storeTsaPasswordIfNeeded(editState).onLeft { return SettingsError.Domain(it.localizableText()).left() }
        return storeProxyPasswordIfNeeded(editState.proxy).mapLeft { error ->
            val reason = error.localizableText()
            if (storesBoth) {
                val takenBack = takeBackTsaPassword(editState, replaced)
                SettingsError.ProxyPasswordNotStored(reason, tsaPasswordStored = !takenBack)
            } else {
                SettingsError.Domain(reason)
            }
        }
    }

    /**
     * Undo what [storeTsaPasswordIfNeeded] stored for [editState]: store [replaced], the password that was
     * there before it, again, or delete the new one when there was none.
     *
     * A deletion tells nothing of its outcome, and a password the store cannot read looks like one it does
     * not hold, so one is deleted only while it can be read back, and is looked for again afterwards.
     *
     * @return Whether the credential store holds what it held before.
     */
    private fun takeBackTsaPassword(editState: GlobalConfigEditState, replaced: Sensitive<String>?): Boolean {
        val store = credentialStore ?: return true
        val service = TimestampServerConfig.CREDENTIAL_SERVICE
        val key = editState.newPasswordKey
        if (replaced != null) return store.setPassword(service, key, replaced).isRight()
        if (store.getPassword(service, key) == null) return false
        store.deletePassword(service, key)
        return store.getPassword(service, key) == null
    }

    /**
     * Persist the proxy password from [proxy] into the OS credential store under
     * [ProxyEditState.newPasswordKey], which names the username, host and port, when the save stores
     * one, as [ProxyEditState.storesPassword] tells.
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     *
     * @return `Unit` when there was nothing to store or the store kept the password, otherwise the
     *   store's error.
     */
    private fun storeProxyPasswordIfNeeded(proxy: ProxyEditState): OperationResult<Unit> {
        if (!proxy.storesPassword) return Unit.right()
        return credentialStore?.setPassword(
            HttpProxyConfig.CREDENTIAL_SERVICE,
            proxy.newPasswordKey,
            proxy.password,
        ) ?: Unit.right()
    }

    /**
     * Persist the TSA password from [editState] into the OS credential store under
     * [GlobalConfigEditState.newPasswordKey], which names the user and the timestamp server, when the
     * save stores one, as [GlobalConfigEditState.storesTimestampPassword] tells.
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     *
     * @return `Unit` when there was nothing to store or the store kept the password, otherwise the
     *   store's error.
     */
    private fun storeTsaPasswordIfNeeded(editState: GlobalConfigEditState): OperationResult<Unit> {
        if (!editState.storesTimestampPassword) return Unit.right()
        return credentialStore?.setPassword(
            TimestampServerConfig.CREDENTIAL_SERVICE,
            editState.newPasswordKey,
            editState.timestampPassword,
        ) ?: Unit.right()
    }

    /**
     * Persist renewal jobs and scheduler config from [editState] into the
     * application configuration, as [ConfigRepository.loadConfig] reads it now, in a single atomic
     * write via [ConfigRepository].
     *
     * @return `Unit` when the write succeeded or there is no [configRepository], otherwise the error
     *   of the read, after which nothing is written, or of the write.
     */
    private suspend fun saveAppLevelConfig(editState: GlobalConfigEditState): OperationResult<Unit> {
        val repo = configRepository ?: return Unit.right()
        val appConfig = repo.loadConfig().getOrElse { return it.left() }
        val jobMap = editState.renewalJobs.associateBy { it.name }
        val defaults = SchedulerConfig()
        val schedulerCfg = SchedulerConfig(
            cliExecutablePath = editState.effectiveSchedulerExecutablePath,
            runAtHour = editState.schedulerHour.toIntOrNull()?.coerceIn(0, 23) ?: defaults.runAtHour,
            runAtMinute = editState.schedulerMinute.toIntOrNull()?.coerceIn(0, 59) ?: defaults.runAtMinute,
            logFilePath = editState.schedulerLogFile.trim().ifBlank { null },
            stalenessNotificationEnabled = editState.stalenessNotificationEnabled,
            stalenessThresholdDays = editState.stalenessThresholdDays.toIntOrNull()?.coerceAtLeast(1)
                ?: defaults.stalenessThresholdDays,
        )
        return repo.saveConfig(
            appConfig.copy(
                renewalJobs = jobMap,
                schedulerConfig = schedulerCfg,
            )
        )
    }

    /**
     * Synchronize the OS scheduler with the current edit state.
     *
     * When renewal jobs exist and an executable path is available (auto-detected or
     * manually entered), the scheduler is installed (or updated), unless its run time or log file
     * is one a save refuses, as [GlobalConfigEditState.schedulerFieldError] tells: that error is
     * returned instead, and the scheduler is left as it was. A save refuses such a field before it
     * gets here, so only an import meets it. A job the user switched off is updated but stays off,
     * unless [GlobalConfigEditState.schedulerSwitchOn] asks for it to be on. Otherwise, the scheduler
     * is uninstalled, as [removeFromScheduler] does. If the [schedulerPort] is not available the
     * method is a no-op.
     *
     * @return The error of a run time or log file a save refuses, a
     *   [SettingsError.SchedulerInstallFailed] when the scheduler install failed, a
     *   [SettingsError.SchedulerRemovalFailed] when the uninstall failed, or `null` on success.
     */
    private fun syncScheduler(editState: GlobalConfigEditState): SettingsError? {
        val port = schedulerPort ?: return null
        val exePath = editState.effectiveSchedulerExecutablePath
        if (editState.renewalJobs.isNotEmpty() && exePath != null) {
            editState.schedulerFieldError?.let { return it }
            return try {
                val defaults = SchedulerConfig()
                port.install(
                    cliExecutablePath = exePath,
                    runAtHour = editState.schedulerHour.toIntOrNull()?.coerceIn(0, 23) ?: defaults.runAtHour,
                    runAtMinute = editState.schedulerMinute.toIntOrNull()?.coerceIn(0, 59) ?: defaults.runAtMinute,
                    logFilePath = editState.schedulerLogFile.trim().ifBlank { null },
                    switchOn = editState.schedulerSwitchOn,
                )
                null
            } catch (e: Exception) {
                SettingsError.SchedulerInstallFailed(e.message)
            }
        } else {
            return removeFromScheduler(port)
        }
    }

    /**
     * Remove the daily renewal job from the OS scheduler behind [port].
     *
     * Task Scheduler's refusal is not reported by [SchedulerPort.uninstall], but leaves the job
     * registered, so whether it still is, is asked afterwards. A failure is told only when the job was
     * registered before, so that where the OS scheduler cannot be reached, a configuration without
     * renewal jobs, for which every save removes the job, can still be saved without an error.
     *
     * @return A [SettingsError.SchedulerRemovalFailed] when a registered job was not removed, with the
     *   reason where one is given, or `null`.
     */
    private fun removeFromScheduler(port: SchedulerPort): SettingsError? {
        val wasSetUp = schedulerStatus().isSetUp
        val failure = try {
            port.uninstall()
            null
        } catch (e: Exception) {
            e
        }
        return SettingsError.SchedulerRemovalFailed(failure?.message)
            .takeIf { wasSetUp && (failure != null || schedulerStatus().isSetUp) }
    }

    /**
     * Whether the OS scheduler has the renewal job registered, and whether the user switched it off
     * there, as [SchedulerPort.status] tells: [SchedulerStatus.NOT_INSTALLED] without a
     * [schedulerPort], and when asking fails. Asking may start a process, so callers run it on
     * [ioDispatcher].
     */
    private fun schedulerStatus(): SchedulerStatus =
        try { schedulerPort?.status() } catch (_: Exception) { null } ?: SchedulerStatus.NOT_INSTALLED

    /**
     * Whether the OS scheduler can register the renewal job on this system at all, as
     * [SchedulerPort.isAvailable] tells, asked on the [ioDispatcher] as finding out may start a
     * process: `false` without a [schedulerPort], and when asking fails.
     */
    private suspend fun schedulerAvailable(): Boolean = withContext(ioDispatcher) {
        try { schedulerPort?.isAvailable() == true } catch (_: Exception) { false }
    }

    /**
     * Whether the OS scheduler job stops running while the user is logged out, as
     * [SchedulerPort.needsLingering] tells, asked on the [ioDispatcher] as finding out may start a
     * process: `false` while the job, whose [status] this is, is not installed or switched off, without
     * a [schedulerPort], and when asking fails.
     */
    private suspend fun schedulerNeedsLingering(status: SchedulerStatus): Boolean =
        status == SchedulerStatus.INSTALLED && withContext(ioDispatcher) {
            try { schedulerPort?.needsLingering() == true } catch (_: Exception) { false }
        }

    /**
     * Whether the Backup section works: on the desktop both export and import, on the web only the
     * export of the server's configuration, as the dialog hides the import there.
     */
    val canBackup: Boolean get() = configArchive != null

    /**
     * Reads the algorithms that the validation policy of a type and, for a custom one, a path lets expire,
     * on the [ioDispatcher] as it reads a file: `null` where no policy can be read, as on the web.
     */
    val readExpiringAlgorithms: (suspend (ValidationPolicyType, String) -> OperationResult<List<ExpiringAlgorithm>>)? =
        policyAlgorithmDates?.let { dates ->
            { type, path -> withContext(ioDispatcher) { dates.expiringAlgorithms(type, path) } }
        }

    /**
     * Build the full-configuration export archive — a ZIP of the configuration plus the trusted
     * certificates referenced by the global and profile scopes.
     *
     * @return The archive bytes, or `null` when no archive backend is available or the export
     *   failed (the failure reason is surfaced via [state]'s `error`).
     */
    suspend fun buildConfigArchive(): ByteArray? {
        val archive = configArchive ?: return null
        return withContext(ioDispatcher) { archive.exportFullConfig() }.fold(
            ifLeft = { error -> _state.update { it.copy(error = SettingsError.Domain(error.localizableText())) }; null },
            ifRight = { it },
        )
    }

    /**
     * Surface the [outcome] of saving the archive [buildConfigArchive] built: a save that failed is
     * shown in [state]'s `error`, while a saved file, a browser download or a dismissed dialog
     * changes nothing.
     */
    fun onArchiveSaved(outcome: SaveOutcome) {
        if (outcome is SaveOutcome.Failed) {
            _state.update { it.copy(error = SettingsError.ArchiveNotSaved(outcome.reason)) }
        }
    }

    /**
     * Import the archive the user chose, as [outcome] reports it: the bytes of a read archive go to
     * [importConfiguration], a file that could not be read is shown in [state]'s `error`, and a
     * dismissed dialog changes nothing.
     */
    fun onArchiveChosen(outcome: ReadOutcome) {
        when (outcome) {
            is ReadOutcome.Read -> importConfiguration(outcome.bytes)
            is ReadOutcome.Failed -> _state.update { it.copy(error = SettingsError.ArchiveNotRead(outcome.reason)) }
            ReadOutcome.Cancelled -> Unit
        }
    }

    /**
     * Import a full-configuration archive, replacing the entire current configuration, then reload
     * the edit state so the dialog reflects the imported values. Failures are surfaced via
     * [state]'s `error`.
     *
     * Before the reload, the OS scheduler job is synced with the imported configuration, as a save
     * syncs it with the form: registered for the imported renewal jobs, with the archive's run time
     * and log file, or removed when there are none or no executable path is known. A job that could
     * not be registered or removed is shown as the error of the reloaded form, which is marked as
     * [GlobalConfigEditState.schedulerInstallPending] like any job [load] finds missing, so that Save
     * can try again. A run time or log file that a save refuses registers nothing: it is shown as
     * that error instead, and the job is left as it was until a save with the field put right.
     *
     * The form is put aside as soon as the archive is imported, view-only and with nothing for Save
     * to write, so that a Save clicked while the job is synced cannot write the form the import
     * replaced over the imported configuration. A save that was still running when the archive was
     * imported leaves the form aside too, rather than make it the baseline of the next Save.
     *
     * @param bytes The ZIP archive bytes chosen by the user.
     */
    fun importConfiguration(bytes: ByteArray) {
        val archive = configArchive ?: return
        _state.update { it.copy(error = null) }
        viewModelScope.launch {
            withContext(ioDispatcher) { archive.importFullConfig(bytes) }.fold(
                ifLeft = { error -> _state.update { it.copy(error = SettingsError.Domain(error.localizableText())) } },
                ifRight = {
                    clearForm()
                    loadShowing(shownError = syncImportedScheduler())
                },
            )
        }
    }

    /**
     * Sync the OS scheduler job with the configuration an import just wrote, as [syncScheduler]
     * syncs it with a saved form, on the [ioDispatcher]. Nothing is synced when the configuration
     * cannot be read, as the reload then shows.
     *
     * @return The reason the job was not registered or not removed, or `null`.
     */
    private suspend fun syncImportedScheduler(): SettingsError? =
        getConfigUseCase().fold(
            ifLeft = { null },
            ifRight = { appConfig ->
                val imported = GlobalConfigEditState.from(
                    config = appConfig.global,
                    renewalJobs = appConfig.renewalJobs,
                    schedulerConfig = appConfig.schedulerConfig,
                    schedulerAutoDetectedPath = autoDetectedExecutablePath,
                )
                withContext(ioDispatcher) { syncScheduler(imported) }
            },
        )
}

