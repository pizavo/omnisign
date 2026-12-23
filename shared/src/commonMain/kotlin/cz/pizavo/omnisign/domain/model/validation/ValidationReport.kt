package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Validation report result.
 *
 * @property documentName Name of the validated document.
 * @property validationTime Point in time at which validation was executed.
 * @property overallResult Aggregated validation outcome.
 * @property signatures Per-signature validation results.
 * @property timestamps Document-level timestamp validation results not associated with a specific signature.
 * @property notices What limits the report as a whole, shown at its top: that the trust store could not be
 *   read, so that the trusted certificates it holds were not used, and what DSS warns of without naming a
 *   signature or timestamp of the document or a certificate of one, such as revocation data it could not
 *   retrieve for another certificate. Each is an OmniSign-authored [LocalizableText.Keyed], or DSS's own
 *   text as a [LocalizableText.Literal] where OmniSign has none for it.
 * @property tlWarnings User-readable notices about trusted list loading issues encountered during validation,
 *   and about nothing else.
 * @property rawReports Pre-marshaled DSS report XML strings keyed by [RawReportFormat].
 *   Populated on every platform for the formats the caller requested via
 *   [cz.pizavo.omnisign.domain.model.parameters.ValidationParameters.rawReportFormats]:
 *   on the JVM by the validation itself, and in the web app by the server, asked for them
 *   through the request's `formats` multipart field. The desktop and web apps request them
 *   all, so that they can export them without validating again. A format DSS could
 *   not produce is missing. Empty when no formats were requested (the CLI without
 *   `--report-out`; the server when its `formats` multipart field is absent).
 */
@Serializable
data class ValidationReport(
    val documentName: String,
    val validationTime: Instant,
    val overallResult: ValidationResult,
    val signatures: List<SignatureValidationResult>,
    val timestamps: List<TimestampValidationResult> = emptyList(),
    /**
     * User-readable notices about trusted list loading issues encountered during validation. A
     * non-empty list means one or more trusted lists could not be used or refreshed (which may affect
     * qualification assessment but does not by itself invalidate a signature), or the EU LOTL could
     * not be downloaded and that left a signature or timestamp INDETERMINATE for want of a trust
     * anchor. Each entry is a [LocalizableText] — OmniSign-authored notices as
     * [LocalizableText.Keyed], propagated text as [LocalizableText.Literal].
     */
    val tlWarnings: List<LocalizableText> = emptyList(),
    val rawReports: Map<RawReportFormat, String> = emptyMap(),
    val notices: List<LocalizableText> = emptyList(),
) {
    /**
     * Highest [SignatureTrustTier] among all signatures that passed validation.
     *
     * Only signatures with [ValidationIndication.TOTAL_PASSED] are considered, so
     * a qualified but *invalid* signature does not contribute to the overall trust badge.
     * Returns [SignatureTrustTier.NOT_QUALIFIED] when no passed signature is qualified
     * or when [overallResult] is not [ValidationResult.VALID].
     */
    val overallTrustTier: SignatureTrustTier
        get() {
            if (overallResult != ValidationResult.VALID) return SignatureTrustTier.NOT_QUALIFIED

            return signatures
                .filter { it.indication == ValidationIndication.TOTAL_PASSED }
                .minOfOrNull { it.trustTier }
                ?: SignatureTrustTier.NOT_QUALIFIED
        }

    /**
     * Whether every signature's trust anchor is on the EU LOTL (or a national trusted list that is
     * a member of it): true when there is at least one signature and all of them are
     * [SignatureValidationResult.euLotlBacked]. Purely reflects trust-anchor membership — independent
     * of the qualification tier ([overallTrustTier]) and of overall validity ([overallResult]).
     */
    val overallEuLotlBacked: Boolean
        get() = signatures.isNotEmpty() && signatures.all { it.euLotlBacked }
}
