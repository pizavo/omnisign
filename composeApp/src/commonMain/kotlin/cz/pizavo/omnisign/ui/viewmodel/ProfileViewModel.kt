package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.ProfileEditState
import cz.pizavo.omnisign.ui.model.ProfileError
import cz.pizavo.omnisign.ui.model.ProfileListState
import cz.pizavo.omnisign.ui.model.ProfilePanelMode
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel managing the profile list panel state.
 *
 * Loads profiles via [ManageProfileUseCase], tracks the currently active profile,
 * and exposes actions for selecting, deselecting, deleting, creating, and editing profiles.
 *
 * @param manageProfileUseCase Use case for CRUD operations on configuration profiles.
 * @param getConfigUseCase Use-case for reading the current application configuration.
 * @param credentialStore Optional OS credential store for persisting TSA passwords.
 * @param trustStore Trust store backing the profile's Trusted Certificates section: the app-managed
 *   one on the desktop, the server's read-only one on the web. `null` only when none is bound, and
 *   the section then renders unavailable.
 * @param ioDispatcher Dispatcher for the credential store calls, which can block until the user
 *   answers the keyring's unlock prompt.
 */
class ProfileViewModel(
    private val manageProfileUseCase: ManageProfileUseCase,
    private val getConfigUseCase: GetConfigUseCase,
    private val credentialStore: CredentialStore? = null,
    private val trustStore: TrustStore? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val _state = MutableStateFlow(ProfileListState())

    private val _initialEditState = MutableStateFlow<ProfileEditState?>(null)

    /** Observable profile list state. */
    val state: StateFlow<ProfileListState> = _state.asStateFlow()

    /**
     * Whether the current profile edit state differs from the originally loaded state.
     *
     * Returns `false` when not in edit mode or when the current edit state
     * matches the initial snapshot (ignoring transient UI fields).
     */
    val hasEditChanges: StateFlow<Boolean> = _state.map { listState ->
        val current = listState.editState
        val initial = _initialEditState.value
        current != null && initial != null && !current.contentEquals(initial)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        refresh()
    }

    /**
     * Reload the profile list and active profile from the configuration store.
     */
    fun refresh() {
        viewModelScope.launch { reload() }
    }

    /**
     * Reload the profile list and active profile from the configuration store, as [refresh] does, and
     * show [error] once the list is reloaded, in place of the error a reload clears.
     *
     * When the stored configuration cannot be read, no profile is listed, the inline new-profile row is
     * closed, and the read's error is shown in place of [error], with [ProfileListState.configUnreadable]
     * set until a reload reads the configuration again. Listing the profiles of a configuration read earlier,
     * or none as if none were stored, would hide that the stored ones are out of reach.
     *
     * @param error An error to show beside the reloaded list, such as the one a change that preceded the
     *   reload returned, or `null` to show none.
     */
    private suspend fun reload(error: ProfileError? = null) {
        _state.update { it.copy(loading = true, error = null) }

        val appConfig = getConfigUseCase().getOrElse { loadError ->
            _state.update {
                it.copy(
                    profiles = emptyList(),
                    activeProfile = null,
                    loading = false,
                    error = ProfileError.Domain(loadError.localizableText()),
                    configUnreadable = true,
                    creatingNew = false,
                )
            }
            return
        }

        manageProfileUseCase.list().fold(
            ifLeft = { listError ->
                _state.update { it.copy(loading = false, error = ProfileError.Domain(listError.localizableText())) }
            },
            ifRight = { profiles ->
                _state.update {
                    it.copy(
                        profiles = profiles.values.toList(),
                        activeProfile = appConfig.activeProfile,
                        loading = false,
                        error = error,
                        configUnreadable = false,
                        globalDisabledHashAlgorithms = appConfig.global.disabledHashAlgorithms,
                        globalDisabledEncryptionAlgorithms = appConfig.global.disabledEncryptionAlgorithms,
                        globalSignatureLevel = appConfig.global.defaultSignatureLevel,
                        globalTrustedLists = appConfig.global.validation.customTrustedLists,
                    )
                }
            },
        )
    }

    /**
     * Activate the profile with the given [name], making it the default for operations.
     * If [name] matches the already-active profile, it is deselected instead.
     *
     * @param name Profile name to select or deselect.
     */
    fun toggleActive(name: String) {
        viewModelScope.launch {
            val target = if (_state.value.activeProfile == name) null else name
            manageProfileUseCase.setActive(target).fold(
                ifLeft = { error ->
                    _state.update { it.copy(error = ProfileError.Domain(error.localizableText())) }
                },
                ifRight = {
                    _state.update { it.copy(activeProfile = target) }
                },
            )
        }
    }

    /**
     * Deselect the currently active profile, clearing it to `null`.
     */
    fun deselectActive() {
        viewModelScope.launch {
            manageProfileUseCase.setActive(null).fold(
                ifLeft = { error ->
                    _state.update { it.copy(error = ProfileError.Domain(error.localizableText())) }
                },
                ifRight = {
                    _state.update { it.copy(activeProfile = null) }
                },
            )
        }
    }

    /**
     * Delete the profile with the given [name] and reload the list, after a failed removal as well: a
     * removal fails after the profile is gone when its trusted certificates cannot be dropped, and the
     * list then shows it gone beside the error.
     *
     * @param name Profile name to remove.
     */
    fun delete(name: String) {
        viewModelScope.launch {
            val error = manageProfileUseCase.remove(name).leftOrNull()
            reload(error?.let { ProfileError.Domain(it.localizableText()) })
        }
    }

    /**
     * Enter inline profile creation mode, showing the new-profile input row, unless the stored configuration
     * cannot be read ([ProfileListState.configUnreadable]), since no profile could be saved then.
     */
    fun startCreate() {
        _state.update { if (it.configUnreadable) it else it.copy(creatingNew = true, error = null) }
    }

    /**
     * Cancel inline profile creation, hiding the new-profile input row.
     */
    fun cancelCreate() {
        _state.update { it.copy(creatingNew = false, error = null) }
    }

    /**
     * Confirm creation of a new profile with the given [name].
     *
     * The name must not be blank, and no stored profile may have it: [ManageProfileUseCase.create] refuses
     * a name that is taken rather than replace that profile, and its error is shown with the creation row
     * left open. On success the creation row is hidden and the profile list is refreshed.
     *
     * @param name The name for the new profile.
     */
    fun confirmCreate(name: String) {
        if (name.isBlank()) {
            _state.update { it.copy(error = ProfileError.NameRequired) }
            return
        }
        viewModelScope.launch {
            val profile = ProfileConfig(name = name.trim())
            manageProfileUseCase.create(profile).fold(
                ifLeft = { error ->
                    _state.update { it.copy(error = ProfileError.Domain(error.localizableText())) }
                },
                ifRight = {
                    _state.update { it.copy(creatingNew = false) }
                    refresh()
                },
            )
        }
    }

    /**
     * Enter profile editing mode for the profile with the given [name].
     *
     * Loads the profile from the config store and switches the panel to
     * [ProfilePanelMode.Editing] with a pre-populated [ProfileEditState].
     *
     * @param name Profile name to edit.
     */
    fun startEdit(name: String) {
        viewModelScope.launch {
            manageProfileUseCase.get(name).fold(
                ifLeft = { error ->
                    _state.update { it.copy(error = ProfileError.Domain(error.localizableText())) }
                },
                ifRight = { profile ->
                    val hasStored = withContext(ioDispatcher) { hasStoredTsaPassword(profile) }
                    val listed = trustStore?.list(TrustScope.Profile(name))
                    val trustedCerts = listed?.getOrNull().orEmpty()
                    val editState = ProfileEditState.from(profile, hasStored, trustedCertificates = trustedCerts)
                        .copy(
                            trustedCertsAvailable = trustStore != null,
                            trustedCertsReadError = listed?.leftOrNull()?.localizableText(),
                        )
                    _initialEditState.value = editState
                    _state.update {
                        it.copy(
                            mode = ProfilePanelMode.Editing(name),
                            editState = editState,
                            error = null,
                        )
                    }
                },
            )
        }
    }

    /**
     * Cancel editing and return to the profile list view. A save that still runs is not cancelled.
     *
     * An error the list got while the editor was open, as a reload or a save of an editor left earlier brings one,
     * has not been seen yet, so the list shows it.
     */
    fun cancelEdit() {
        _initialEditState.value = null
        _state.update {
            it.copy(
                mode = ProfilePanelMode.Listing,
                editState = null,
            )
        }
    }

    /**
     * Apply a field-level transformation to the current [ProfileEditState].
     *
     * @param transform Function that receives the current edit state and returns the updated one.
     */
    fun updateEditState(transform: (ProfileEditState) -> ProfileEditState) {
        _state.update { current ->
            val editState = current.editState ?: return@update current
            current.copy(editState = transform(editState))
        }
    }

    /**
     * Parse and stage a trusted-certificate addition for the profile being edited (committed on [saveEdit]).
     *
     * The certificate is parsed via [cz.pizavo.omnisign.domain.repository.TrustStore.inspect] so the
     * staged row can show its subject and expiry. If its fingerprint is already trusted in this
     * profile (in the baseline minus pending removals, or already staged), nothing is staged and an
     * "already trusted" message is surfaced via [ProfileEditState.trustedCertAddError]. A parse
     * failure surfaces the same way. A no-op when not editing or when no trust store backend is present.
     *
     * @param bytes Raw certificate file content (PEM or DER).
     * @param type Trust role to grant when applied.
     * @param source Path the certificate was read from, recorded as provenance on save.
     */
    fun stageEditedProfileTrustedCert(bytes: ByteArray, type: TrustedCertificateType, source: String) {
        val store = trustStore ?: return
        viewModelScope.launch {
            store.inspect(bytes).fold(
                ifLeft = { error -> updateEditState { it.copy(trustedCertAddError = TrustedCertAddError.Domain(error.localizableText())) } },
                ifRight = { parsed ->
                    _state.update { current ->
                        val editState = current.editState ?: return@update current
                        val trustedFingerprints = editState.trustedCertificates
                            .filter { it.fingerprint !in editState.pendingTrustedCertRemovals }
                            .map { it.fingerprint } +
                            editState.pendingTrustedCertAdds.map { it.fingerprint }
                        val updated = if (parsed.fingerprint in trustedFingerprints) {
                            editState.copy(trustedCertAddError = TrustedCertAddError.AlreadyTrustedInProfile)
                        } else {
                            editState.copy(
                                pendingTrustedCertAdds = editState.pendingTrustedCertAdds + PendingTrustedCert(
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
                        current.copy(editState = updated)
                    }
                },
            )
        }
    }

    /**
     * Persist the current edit state as a profile and return to the listing view.
     *
     * Stores a newly entered TSA password in the OS credential store first, which can wait for the
     * keyring to be unlocked, but only once [ManageProfileUseCase.checkUpsertFrom] accepts the profile,
     * so that a profile that is refused leaves no password behind. What the user changed is then put
     * onto the profile as it is stored by that time ([profileToSave]), in one change of the
     * configuration ([ManageProfileUseCase.upsertFrom]), so that what Settings, an import or the CLI
     * changed while the form was open, that wait included, is kept, and the profile list is refreshed.
     * A password the store does not keep becomes the error and nothing is saved, so the profile never
     * names a password that is not there, and a failed read becomes the error too. A password entered
     * while the credential store keeps passwords in memory only, where it would be gone once the
     * application exits, is refused the same way before anything is stored
     * ([ProfileError.TsaPasswordNotKept]). An error from the save or from
     * the trust store is kept as localizable text, so the panel shows it in the UI's language.
     *
     * The form can be edited while the save runs. Such edits are neither saved nor lost: they stay in the
     * form, which then stays open, as it does after an error ([finishSave]). When the editor is left
     * meanwhile, also when it or another one is opened since, the save still writes everything but leaves
     * the editor alone, and an error is shown with the profile list. Nothing happens while a save of the
     * form already runs.
     */
    fun saveEdit() {
        val editState = _state.value.editState?.takeUnless { it.saving } ?: return
        if (editState.storesTimestampPassword && credentialStore?.isPersistent == false) {
            _state.update { it.copy(editState = editState.copy(error = ProfileError.TsaPasswordNotKept)) }
            return
        }
        val loadedForm = _initialEditState.value
        _state.update { it.copy(editState = editState.copy(saving = true, error = null)) }
        viewModelScope.launch {
            manageProfileUseCase.checkUpsertFrom { profileToSave(editState, it) }
                .flatMap { withContext(ioDispatcher) { storeTsaPasswordIfNeeded(editState) } }
                .flatMap { manageProfileUseCase.upsertFrom { profileToSave(editState, it) } }
                .fold(
                    ifLeft = { refusal ->
                        val error = ProfileError.Domain(refusal.localizableText())
                        if (isBeingSaved(loadedForm)) {
                            updateEditState { it.copy(saving = false, error = error) }
                        } else {
                            _state.update { it.copy(error = error) }
                        }
                    },
                    ifRight = { saved -> finishSave(editState, saved, loadedForm) },
                )
        }
    }

    /**
     * Whether the editor that was open when a save was clicked, with [loadedForm] as what its form was compared
     * with, is still open and waits for that save. Each opening of an editor loads a form of its own, so an editor
     * that was left, and opened again since, is not taken for it, whichever profile it shows.
     */
    private fun isBeingSaved(loadedForm: ProfileEditState?): Boolean =
        _initialEditState.value === loadedForm && _state.value.editState?.saving == true

    /**
     * Finish a save that was clicked while the form was [clicked], once the profile is stored as [saved]: apply the
     * staged certificate changes, return to the profile list and reload it. The editor stays open when the trust
     * store refused a certificate, whose error it then shows, and when the form was edited while the save ran
     * ([stayOpenAfterSave]). An editor that no longer waits for this save ([isBeingSaved], which [loadedForm] is
     * for) is left alone, and the list then shows the error.
     */
    private suspend fun finishSave(clicked: ProfileEditState, saved: ProfileConfig, loadedForm: ProfileEditState?) {
        val error = trustStore?.let { store ->
            applyStagedTrustedCertChanges(
                store = store,
                scope = TrustScope.Profile(clicked.profileName),
                removals = clicked.pendingTrustedCertRemovals,
                additions = clicked.pendingTrustedCertAdds,
            )
        }?.let { ProfileError.Domain(it.localizableText()) }
        val shown = when {
            !isBeingSaved(loadedForm) -> false
            error == null && _state.value.editState?.contentEquals(clicked) == true -> {
                cancelEdit()
                false
            }
            else -> stayOpenAfterSave(clicked, saved, error, loadedForm)
        }
        reload(error.takeUnless { shown })
    }

    /**
     * The profile that saving [editState] writes over the stored [config]: what the user changed in the form
     * put onto the profile as it is stored there, or as it was loaded when it is no longer stored, with a
     * timestamp toggle left on Inherit resolved against the global level of [config] (see
     * [ProfileEditState.toProfileConfig]).
     */
    private fun profileToSave(editState: ProfileEditState, config: AppConfig): ProfileConfig =
        editState.toProfileConfig(
            globalLevel = config.global.defaultSignatureLevel,
            base = config.profiles[editState.profileName] ?: editState.loadedProfile,
        )

    /**
     * Leave the editor open with [error], if any, after a save that was [clicked] and wrote [saved]. Every field
     * shows [saved] and has it as its new baseline, so that the next save takes none of them for a change of the
     * user, unless it was edited while the save ran. A TSA password the save stored is cleared from the form. The
     * staged certificates stay staged when the trust store refused one, and otherwise only those that were staged
     * while the save ran, as the others are among those the trust store lists.
     *
     * @return Whether the editor still waited for the save ([isBeingSaved]). If not, it is left alone.
     */
    private suspend fun stayOpenAfterSave(
        clicked: ProfileEditState,
        saved: ProfileConfig,
        error: ProfileError?,
        loadedForm: ProfileEditState?,
    ): Boolean {
        val hasStored = withContext(ioDispatcher) { hasStoredTsaPassword(saved) }
        val listed = trustStore?.takeIf { error == null }?.list(TrustScope.Profile(saved.name))
        val baseline = ProfileEditState.from(
            profile = saved,
            hasStoredPassword = hasStored,
            trustedCertificates = if (listed == null) clicked.trustedCertificates else listed.getOrNull().orEmpty(),
        ).copy(
            trustedCertsAvailable = clicked.trustedCertsAvailable,
            trustedCertsReadError = if (listed == null) {
                clicked.trustedCertsReadError
            } else {
                listed.leftOrNull()?.localizableText()
            },
        )
        if (!isBeingSaved(loadedForm)) return false
        _initialEditState.value = baseline
        updateEditState { live ->
            live.putOnto(stored = baseline, loaded = clicked).copy(
                loadedProfile = saved,
                hasStoredPassword = baseline.hasStoredPassword,
                saving = false,
                error = error,
            ).let {
                if (listed == null) it else it.copy(
                    trustedCertificates = baseline.trustedCertificates,
                    trustedCertsReadError = baseline.trustedCertsReadError,
                    pendingTrustedCertAdds = it.pendingTrustedCertAdds - clicked.pendingTrustedCertAdds.toSet(),
                    pendingTrustedCertRemovals = it.pendingTrustedCertRemovals - clicked.pendingTrustedCertRemovals,
                )
            }
        }
        return true
    }

    /**
     * Check whether a TSA password is stored under the credential key of [profile]'s timestamp server,
     * provided the key belongs to that server ([TimestampServerConfig.ownCredentialKey]).
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     */
    private fun hasStoredTsaPassword(profile: ProfileConfig): Boolean {
        val key = profile.timestampServer?.ownCredentialKey() ?: return false
        return credentialStore?.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key) != null
    }

    /**
     * Persist the TSA password from [editState] into the OS credential store under
     * [ProfileEditState.newPasswordKey], which names the user and the timestamp server, when the save
     * stores one, as [ProfileEditState.storesTimestampPassword] tells.
     *
     * Blocks while the keyring asks to be unlocked, so callers run it on [ioDispatcher].
     *
     * @return `Unit` when there was nothing to store or the store kept the password, otherwise the
     *   store's error.
     */
    private fun storeTsaPasswordIfNeeded(editState: ProfileEditState): OperationResult<Unit> {
        if (!editState.storesTimestampPassword) return Unit.right()
        return credentialStore?.setPassword(
            TimestampServerConfig.CREDENTIAL_SERVICE,
            editState.newPasswordKey,
            editState.timestampPassword,
        ) ?: Unit.right()
    }
}
