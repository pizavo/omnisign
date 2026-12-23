package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO representing a complete [cz.pizavo.omnisign.domain.model.validation.ValidationReport].
 *
 * This is a platform-agnostic, `kotlinx.serialization`-backed model intended for
 * JSON export from both CLI and desktop/server UIs. It contains only the
 * validation data — no CLI-specific envelope fields such as `success` or `error`.
 *
 * @property documentName Name of the validated document.
 * @property validationTime ISO-8601 timestamp of the validation execution.
 * @property overallResult Aggregated validation outcome name.
 * @property overallTrustTier Highest eIDAS trust tier among all passed signatures (e.g. "QUALIFIED_QSCD"), or `null` when not qualified.
 * @property overallEuLotlBacked True when the document has signatures and the trust anchor of every
 *   one is on the EU LOTL; see [cz.pizavo.omnisign.domain.model.validation.ValidationReport.overallEuLotlBacked].
 * @property signatures Per-signature validation results.
 * @property timestamps Document-level timestamp results.
 * @property summary Counters of passed / failed / indeterminate signatures.
 * @property tlWarnings Trusted-list loading warnings, if any, and no others.
 * @property notices What limits the report as a whole, if anything, warnings about no signature or
 *   timestamp of the document among it; see
 *   [cz.pizavo.omnisign.domain.model.validation.ValidationReport.notices].
 */
@Serializable
data class JsonValidationReport(
    val documentName: String,
    val validationTime: String,
    val overallResult: String,
    val overallTrustTier: String?,
    val overallEuLotlBacked: Boolean,
    val signatures: List<JsonSignatureReport>,
    val timestamps: List<JsonTimestampReport>,
    val summary: JsonValidationSummary?,
    val tlWarnings: List<String>,
    val notices: List<String>,
)
