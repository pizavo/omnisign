package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for a single signature within a validation report.
 *
 * @property signatureId DSS internal signature identifier.
 * @property indication Overall validation indication.
 * @property subIndication Optional sub-indication detail.
 * @property signedBy Human-readable signer name.
 * @property signatureLevel PAdES signature level string.
 * @property signatureTime ISO-8601 best signature time, or `null` when it is unknown.
 * @property qualification eIDAS qualification label.
 * @property trustTier eIDAS trust tier classification name (e.g. "QUALIFIED_QSCD", "QUALIFIED", "NOT_QUALIFIED").
 * @property euLotlBacked True when the signature's trust anchor is on the EU LOTL.
 * @property policyUntrusted True when the active scope's trust policy trusts the signature's trust
 *   anchor, a certificate of the trust store, for timestamping only. Such a signature keeps the
 *   [indication] DSS gave it, but the report's overall result is never VALID with it; the reason is
 *   the last entry of [errors].
 * @property hashAlgorithm Digest algorithm name.
 * @property encryptionAlgorithm Encryption algorithm name.
 * @property certificate Signing certificate details.
 * @property revocations Revocation checks DSS found or performed for the signing certificate.
 * @property errors AdES validation errors.
 * @property warnings AdES validation warnings.
 * @property infos AdES informational messages.
 * @property qualificationErrors eIDAS qualification errors.
 * @property qualificationWarnings eIDAS qualification warnings.
 * @property qualificationInfos eIDAS qualification informational messages.
 * @property timestamps Timestamp tokens embedded within this signature.
 */
@Serializable
data class JsonSignatureReport(
    val signatureId: String,
    val indication: String,
    val subIndication: String?,
    val signedBy: String,
    val signatureLevel: String,
    val signatureTime: String?,
    val qualification: String?,
    val trustTier: String?,
    val euLotlBacked: Boolean,
    val policyUntrusted: Boolean,
    val hashAlgorithm: String?,
    val encryptionAlgorithm: String?,
    val certificate: JsonCertificateReport,
    val revocations: List<JsonRevocationReport>,
    val errors: List<String>,
    val warnings: List<String>,
    val infos: List<String>,
    val qualificationErrors: List<String>,
    val qualificationWarnings: List<String>,
    val qualificationInfos: List<String>,
    val timestamps: List<JsonTimestampReport>,
)
