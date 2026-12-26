package cz.pizavo.omnisign.domain.model.result

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * A signature that cannot be preserved any more while its document can still be renewed for the others.
 *
 * Either its chance has passed: it is not archived, its signing certificate has expired, and the document holds no
 * revocation data that counts for that certificate, or only data issued after it expired. None could be obtained
 * either: the issuer of an expired certificate may stop reporting on it, or gave no answer. Or its certificate has
 * expired and nothing proves that it was made before, as it has no timestamp or none that counts ([isUnproven]). Or
 * nobody it can be checked with is trusted ([isUntrusted]). Or there is nothing to preserve, as the signature does not
 * verify ([isBroken]), whatever its level.
 *
 * @property id The identifier DSS gives the signature, which no extension of the document changes.
 * @property signer The name in the signing certificate, or `null` when that certificate is not in the document. Nobody
 *   can verify the signature then, and it [isBroken].
 * @property expiredAt When that certificate expired, or `null` when the signature is lost for another reason: because
 *   it does not verify, or because it [isUntrusted].
 * @property isUnproven Whether the signature is lost for the want of a timestamp that counts, not of revocation data
 *   for its own certificate. A timestamp counts only while the certificate of the server that made it can be checked,
 *   so one whose authority gives no answer today may count again tomorrow. Where the configuration allows expired
 *   certificates, no signature is lost for that.
 * @property isUntrusted Whether the signature is lost because its certificate, or that of a server that timestamped it,
 *   leads to no trusted certificate. No revocation data is looked for then, so the signature cannot reach B-LT until
 *   the configuration or the trust store trusts the authority behind that certificate.
 */
@Serializable
data class LostSignature(
    val id: String,
    val signer: String?,
    val expiredAt: Instant?,
    val isUnproven: Boolean = false,
    val isUntrusted: Boolean = false,
) {
    /**
     * Whether the signature is lost because it does not verify: it or the document was changed after it was made, or
     * its signing certificate is missing.
     */
    val isBroken: Boolean get() = expiredAt == null && !isUntrusted
}
