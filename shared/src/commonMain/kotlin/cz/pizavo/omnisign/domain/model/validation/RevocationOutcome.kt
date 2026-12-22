package cz.pizavo.omnisign.domain.model.validation

import kotlin.time.Instant

/**
 * The signing certificate's revocation status at the time a signature is judged against, its
 * best-signature-time, as [revocationOutcome] reads it from the dates its revocation checks give.
 */
sealed interface RevocationOutcome {
    /**
     * A check says the certificate had been revoked by then, or that it was revoked at all when that
     * time is unknown.
     */
    data object Revoked : RevocationOutcome

    /**
     * The certificate was still valid then and was revoked only later.
     *
     * @property on The earliest revocation date a check gives.
     */
    data class RevokedLater(val on: Instant) : RevocationOutcome

    /**
     * A check that says the certificate is good, and that the validation did not reject, covers
     * that time, being issued then or later or still current then, and no check says it was
     * revoked.
     */
    data object NotRevoked : RevocationOutcome

    /**
     * No check settles the status at that time: every good one had stopped being current before
     * it or was rejected by the validation, or none gives a status. Nor does any settle it when that
     * time is unknown, unless one says the certificate was revoked.
     */
    data object Undetermined : RevocationOutcome
}
