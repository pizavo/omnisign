package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Validation result for a single signature.
 *
 * @property signatureId DSS internal identifier for this signature.
 * @property indication Overall validation indication. A timestamp that is
 *   [TimestampValidationResult.policyUntrusted] never makes it more favourable.
 * @property subIndication Optional sub-indication providing additional detail.
 * @property errors AdES validation errors for this signature. A [LocalizableText] per message so
 *   OmniSign-authored entries (e.g. the per-reference trust-policy distrust reason) localize as
 *   [LocalizableText.Keyed], while DSS report text — already rendered in the report locale by
 *   `setLocale` — is carried verbatim as [LocalizableText.Literal].
 * @property warnings AdES validation warnings for this signature, [LocalizableText] like [errors]:
 *   OmniSign-authored entries (disabled-algorithm and revocation-coverage warnings) are
 *   [LocalizableText.Keyed]; DSS report text is [LocalizableText.Literal].
 * @property infos AdES informational messages for this signature (DSS report text, verbatim).
 * @property qualificationErrors eIDAS qualification errors (e.g. certificate not on a trusted list).
 * @property qualificationWarnings eIDAS qualification warnings (e.g. unexpected key-usage).
 * @property qualificationInfos eIDAS qualification informational messages.
 * @property signedBy Human-readable signer name from the certificate.
 * @property signatureLevel PAdES signature level (e.g. "PAdES-BASELINE-LTA").
 * @property signatureTime Point in time of the best signature time as determined by DSS, or `null` when
 *   DSS gives none. An unknown time never vouches for the certificate: see [revocationOutcome].
 * @property certificate Signing certificate details.
 * @property signatureQualification eIDAS qualification of the signature (e.g. "QESig", "AdESig").
 * @property trustTier Derived eIDAS trust tier based on the signature qualification — see [SignatureTrustTier].
 * @property euLotlBacked True when the signature's eIDAS qualification trust anchor is on the EU
 *   LOTL (or a national trusted list that is a member of it), as opposed to a user-added custom
 *   trusted list. It says where the qualification of the signing certificate comes from, not that
 *   the signature is a Qualified Electronic Signature, even with a [SignatureTrustTier.QUALIFIED_QSCD]
 *   [trustTier]: that tier is certificate-level, and DSS gives it to seals and to failed and
 *   indeterminate signatures too. An EU-recognised Qualified Electronic Signature also needs the
 *   [signatureQualification] `QESig` and the [indication] [ValidationIndication.TOTAL_PASSED].
 * @property hashAlgorithm Digest algorithm used in the signature (e.g. "SHA256").
 * @property encryptionAlgorithm Encryption algorithm of the signing key (e.g. "RSA", "ECDSA").
 * @property timestamps Timestamp tokens embedded within or covering this signature (e.g., signature timestamps).
 * @property policyUntrusted True when DSS validated the signature but the active scope's
 *   per-reference trust policy distrusts its terminating anchor for signing (it is trusted for
 *   timestamping only). Distinct from a cryptographic failure; the reason is appended to [errors].
 *   A signature that only a trusted certificate which is no certificate authority vouches for is not
 *   marked: it has the [indication] of one whose chain reaches no trusted certificate.
 * @property revocations Every revocation check DSS found or performed for the signing certificate
 *   (method, responder, times, and whether the data was embedded in the document and timestamp-
 *   sealed). Often holds both an embedded token and a fresh online one; all are surfaced rather
 *   than one being chosen. Empty when no revocation data is available for the signature.
 */
@Serializable
data class SignatureValidationResult(
    val signatureId: String,
    val indication: ValidationIndication,
    val subIndication: String? = null,
    val errors: List<LocalizableText> = emptyList(),
    val warnings: List<LocalizableText> = emptyList(),
    val infos: List<String> = emptyList(),
    val qualificationErrors: List<String> = emptyList(),
    val qualificationWarnings: List<String> = emptyList(),
    val qualificationInfos: List<String> = emptyList(),
    val signedBy: String,
    val signatureLevel: String,
    val signatureTime: Instant? = null,
    val certificate: CertificateInfo,
    val signatureQualification: String? = null,
    val trustTier: SignatureTrustTier = SignatureTrustTier.NOT_QUALIFIED,
    val euLotlBacked: Boolean = false,
    val hashAlgorithm: String? = null,
    val encryptionAlgorithm: String? = null,
    val timestamps: List<TimestampValidationResult> = emptyList(),
    val policyUntrusted: Boolean = false,
    val revocations: List<RevocationInfo> = emptyList(),
)
