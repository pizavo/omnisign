package cz.pizavo.omnisign.ui.viewmodel

import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.ui.model.PendingTrustedCert

/**
 * Apply staged trusted-certificate changes for [scope] to the [store] when a form is saved.
 *
 * Removals are applied first, then additions. A removal of a fingerprint the scope no longer
 * references is tolerated (treated as success) and adding an already-present certificate replaces
 * its type, so applying the same staged change set again is safe — a save retried after a partial
 * failure does not error on changes that already took effect.
 *
 * @param store The app-managed trust store to write to.
 * @param scope The scope the changes belong to (global or a profile).
 * @param removals Fingerprints staged for removal from [scope].
 * @param additions Certificates staged for addition to [scope].
 * @return `null` on success, or the store's error for the first failure, which the caller renders
 *   in the UI's language.
 */
internal suspend fun applyStagedTrustedCertChanges(
    store: TrustStore,
    scope: TrustScope,
    removals: Set<String>,
    additions: List<PendingTrustedCert>,
): OperationError? {
    for (fingerprint in removals) {
        val error = store.remove(scope, fingerprint).fold(
            ifLeft = { it.takeUnless { error -> error is TrustStoreError.NotFound } },
            ifRight = { null },
        )
        if (error != null) return error
    }
    for (addition in additions) {
        val error = store.add(scope, addition.bytes, addition.type, addition.source).fold(
            ifLeft = { it },
            ifRight = { null },
        )
        if (error != null) return error
    }
    return null
}

/**
 * Undo the removal of the certificate with [fingerprint] that an edit form stages, so that saving the
 * form leaves the certificate in its scope as it was.
 *
 * A certificate staged for removal can be added again, which is how its trust role is changed. That
 * staged addition is dropped together with the removal, since it would otherwise be applied on save
 * and replace the role of the certificate the user has just kept.
 *
 * @param fingerprint Fingerprint of the certificate whose removal is undone.
 * @param additions Certificates the form stages for addition.
 * @param removals Fingerprints the form stages for removal.
 * @param restage Builds the form's new state from the additions and removals that stay staged.
 * @return The form's new state.
 */
internal fun <S> undoStagedTrustedCertRemoval(
    fingerprint: String,
    additions: List<PendingTrustedCert>,
    removals: Set<String>,
    restage: (additions: List<PendingTrustedCert>, removals: Set<String>) -> S,
): S = restage(additions.filter { it.fingerprint != fingerprint }, removals - fingerprint)
