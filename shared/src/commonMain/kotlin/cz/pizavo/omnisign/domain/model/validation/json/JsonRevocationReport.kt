package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for one revocation check performed for the signing certificate.
 *
 * @property method Revocation mechanism — "OCSP" or "CRL".
 * @property status Status the responder asserted — "GOOD", "REVOKED", or "UNKNOWN".
 * @property revoked True when [status] is "REVOKED".
 * @property embedded Whether the token came from inside the document (vs. a remote fetch or cache).
 * @property sealedByTimestamp Whether a document/archive timestamp that passed validation, and that the trust
 *   policy accepts, covers the token and so proves when it already existed.
 * @property origin Raw DSS revocation origin (e.g. "DSS_DICTIONARY", "EXTERNAL").
 * @property sourceUrl Address the token was obtained from, when DSS recorded one; `null` for embedded tokens.
 * @property producedAt ISO-8601 responder production time (OCSP `producedAt` / CRL signing time).
 * @property thisUpdate ISO-8601 start of the validity window the responder vouches for.
 * @property nextUpdate ISO-8601 end of the validity window.
 * @property revocationDate ISO-8601 revocation date; only meaningful when [revoked].
 * @property reason Revocation reason code; only meaningful when [revoked].
 * @property accepted Whether the validation accepted the check as evidence about the certificate;
 *   `null` when the report does not say. See [cz.pizavo.omnisign.domain.model.validation.RevocationInfo.accepted].
 */
@Serializable
data class JsonRevocationReport(
    val method: String,
    val status: String,
    val revoked: Boolean,
    val embedded: Boolean,
    val sealedByTimestamp: Boolean,
    val origin: String,
    val sourceUrl: String?,
    val producedAt: String?,
    val thisUpdate: String?,
    val nextUpdate: String?,
    val revocationDate: String?,
    val reason: String?,
    val accepted: Boolean?,
)
