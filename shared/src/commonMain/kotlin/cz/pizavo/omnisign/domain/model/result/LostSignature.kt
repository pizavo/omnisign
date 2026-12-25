package cz.pizavo.omnisign.domain.model.result

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * A signature whose chance to be preserved has passed while its document can still be renewed for the others.
 *
 * It is not archived, its signing certificate has expired, and the document holds no revocation data that counts for
 * that certificate, or only data issued after it expired. None can be obtained any more, since the issuer of an expired
 * certificate stops reporting on it.
 *
 * @property id The identifier DSS gives the signature, which no extension of the document changes.
 * @property signer The name in the signing certificate, or `null` when it has none.
 * @property expiredAt When that certificate expired.
 */
@Serializable
data class LostSignature(
    val id: String,
    val signer: String?,
    val expiredAt: Instant,
)
