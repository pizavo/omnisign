package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.ui.model.TrustedCertsPanelState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel for the read-only trusted certificates overview panel.
 *
 * The [TrustStore] is the source of truth for directly-trusted certificates.
 * This ViewModel reads the active profile name from the configuration, then lists the
 * certificates referenced by the global scope and the active profile scope so the UI can
 * present them in separate, clearly labeled sections. The panel is view-only; on the desktop,
 * adding and removing certificates happens in the Settings dialog (global scope) and the profile
 * editor (profile scope), staged with the rest of those forms.
 *
 * A configuration that cannot be read leaves the active profile unknown, which the state reports as
 * [TrustedCertsPanelState.configError], beside the global certificates and any error of the store.
 *
 * On the web the store is the server's, read through a [read-only][TrustStore.readOnly] remote
 * store, which the panel state passes on, as its certificates are changed on the server only. Where
 * no [TrustStore] is bound, the panel state is marked unavailable and rendered empty.
 *
 * @param getConfigUseCase Use-case for reading the current application configuration.
 * @param trustStore Trust store the panel lists: the desktop's app-managed one, or the web's
 *   read-only view of the server's; `null` where neither is bound.
 */
class TrustedCertsViewModel(
    private val getConfigUseCase: GetConfigUseCase,
    private val trustStore: TrustStore? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(
        TrustedCertsPanelState(available = trustStore != null, readOnly = trustStore?.readOnly == true),
    )

    /** Observable panel state. */
    val state: StateFlow<TrustedCertsPanelState> = _state.asStateFlow()

    /**
     * Reload trusted certificates from the trust store.
     *
     * Resolves the active profile name from the configuration, then lists the global scope
     * and (when a profile is active) the active profile scope. When the configuration cannot be read,
     * the global scope is listed alone and the read's error is reported. A scope the store cannot read
     * has no list in the state, beside the store's error. A no-op load that yields an empty, unavailable
     * state when no [TrustStore] backend is present.
     *
     * Call this when the panel becomes visible, after the user saves certificate changes in the
     * Settings dialog or the profile editor, and after the certificate view of a validation report
     * has added a certificate or changed its role, which can happen while the panel is open. It may
     * be called from any thread.
     */
    fun refresh() {
        val store = trustStore ?: run {
            _state.update { TrustedCertsPanelState(available = false) }
            return
        }
        _state.update { it.copy(loading = true, error = null, configError = null) }
        viewModelScope.launch {
            val config = getConfigUseCase()
            val activeProfileName = config.getOrNull()?.activeProfile

            val globalResult = store.list(TrustScope.Global)
            val profileResult = activeProfileName?.let { store.list(TrustScope.Profile(it)) }

            val error = globalResult.fold(ifLeft = { it.localizableText() }, ifRight = { null })
                ?: profileResult?.fold(ifLeft = { it.localizableText() }, ifRight = { null })

            _state.update {
                TrustedCertsPanelState(
                    profileName = activeProfileName,
                    profileCertificates = if (profileResult == null) emptyList() else profileResult.getOrNull(),
                    globalCertificates = globalResult.getOrNull(),
                    available = true,
                    readOnly = store.readOnly,
                    loading = false,
                    error = error,
                    configError = config.leftOrNull()?.localizableText(),
                )
            }
        }
    }
}
