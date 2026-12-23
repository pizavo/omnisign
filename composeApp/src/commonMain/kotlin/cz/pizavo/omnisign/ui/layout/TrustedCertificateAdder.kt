package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.compositionLocalOf
import arrow.core.getOrElse
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import cz.pizavo.omnisign.ui.model.TrustedCertificateAddOutcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Capability to add a certificate directly to the trust store, surfaced to the certificate-details
 * dialog (deep inside the validation report) via [LocalTrustedCertificateAdder] so the intermediate
 * composables need not thread it through — mirroring how `LocalToastService` is provided at the
 * layout root and consumed in dialogs.
 *
 * Provided where the trust store and the active profile are known (the island layout); absent
 * (`null`) where the store is read-only, as the server's is on the web, or no store is bound, which
 * hides the "add to trusted" action.
 *
 * Adding never takes a role away from a certificate. The role it already has in the target scope is
 * the type of that scope's reference to it or, in a profile scope without one, the type of the
 * global scope's reference, which applies to the profile as well. When that role covers the one
 * asked for, being [TrustedCertificateType.ANY] or the same role, nothing is written. When it is the
 * other role, the certificate is trusted as [TrustedCertificateType.ANY] in the target scope
 * instead, so that it keeps both: the scope's reference changes type, or the profile gains a
 * reference of its own. Otherwise it is added in the role asked for. Every write commits directly —
 * there is no staging.
 *
 * @property activeProfileName Name of the currently selected profile, or `null` when none is
 *   selected — in which case only the global scope is offered.
 * @param store The trust store to add to; the layout provides no adder over a read-only one.
 * @param ioDispatcher Dispatcher the trust store is called on.
 * @param onChanged Called after each write, so that a list of the trusted certificates shown beside
 *   the dialog can be reloaded, and not when nothing was written. It runs on [ioDispatcher] before
 *   [add] returns, so it is called even when the dialog that asked for the write has closed meanwhile.
 */
class TrustedCertificateAdder(
    val activeProfileName: String?,
    private val store: TrustStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onChanged: () -> Unit = {},
) {
    /**
     * Trust [der] in the role [type] in the active profile's scope when [toActiveProfile] is `true`
     * and a profile is selected, otherwise in the global scope, keeping any role it already has there.
     *
     * @return What was written, or why nothing was.
     */
    suspend fun add(
        der: ByteArray,
        toActiveProfile: Boolean,
        type: TrustedCertificateType,
    ): TrustedCertificateAddOutcome = withContext(ioDispatcher) {
        addTo(TrustScope.of(if (toActiveProfile) activeProfileName else null), der, type).also { outcome ->
            if (outcome !is TrustedCertificateAddOutcome.NotAdded) onChanged()
        }
    }

    /**
     * Trust [der] in the role [type] in [scope], keeping the role it already has there, as
     * [TrustedCertificateAdder] describes.
     */
    private suspend fun addTo(
        scope: TrustScope,
        der: ByteArray,
        type: TrustedCertificateType,
    ): TrustedCertificateAddOutcome {
        val fingerprint = store.inspect(der).getOrElse { return notAdded(it) }.fingerprint
        val ownType = typeIn(scope, fingerprint).getOrElse { return notAdded(it) }
        val heldType = when {
            ownType != null || scope == TrustScope.Global -> ownType
            else -> typeIn(TrustScope.Global, fingerprint).getOrElse { return notAdded(it) }
        }
        return when {
            heldType == null -> store.add(scope = scope, certBytes = der, type = type, source = ADDED_FROM)
                .fold(::notAdded) { TrustedCertificateAddOutcome.Added }

            heldType == TrustedCertificateType.ANY || heldType == type -> TrustedCertificateAddOutcome.NotAdded(
                if (ownType != null && scope is TrustScope.Profile) TrustedCertAddError.AlreadyTrustedInProfile
                else TrustedCertAddError.AlreadyTrusted,
            )

            ownType != null -> store.setType(scope, fingerprint, TrustedCertificateType.ANY)
                .fold(::notAdded) { TrustedCertificateAddOutcome.Widened(heldType) }

            else -> store.add(scope = scope, certBytes = der, type = TrustedCertificateType.ANY, source = ADDED_FROM)
                .fold(::notAdded) { TrustedCertificateAddOutcome.Widened(heldType) }
        }
    }

    /**
     * The role in which [scope]'s reference to the certificate with [fingerprint] trusts it, or
     * `null` when the scope has no reference to it.
     */
    private suspend fun typeIn(scope: TrustScope, fingerprint: String): OperationResult<TrustedCertificateType?> =
        store.list(scope).map { certificates -> certificates.find { it.fingerprint == fingerprint }?.type }

    /**
     * The outcome reporting that the trust store failed with [error].
     */
    private fun notAdded(error: OperationError): TrustedCertificateAddOutcome =
        TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.Domain(error.localizableText()))
}

/**
 * Provenance the trust store records for a certificate added from a validation report.
 */
private const val ADDED_FROM = "validation report"

/**
 * Provides the [TrustedCertificateAdder] to the certificate-details dialog; `null` when the trust
 * store is read-only, as the server's is on the web, or none is bound, which hides the add-to-trusted
 * control.
 */
val LocalTrustedCertificateAdder = compositionLocalOf<TrustedCertificateAdder?> { null }
