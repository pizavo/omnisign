package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for a single timestamp within a validation report.
 *
 * @property timestampId DSS internal timestamp token identifier.
 * @property type Human-readable timestamp type.
 * @property indication Overall validation indication for this timestamp.
 * @property subIndication Optional sub-indication detail.
 * @property productionTime ISO-8601 timestamp production time, or `null` when it is unknown.
 * @property qualification Qualification level label.
 * @property tsaSubjectDN TSA certificate subject distinguished name.
 * @property euLotlBacked True when the TSA's trust anchor is on the EU LOTL.
 * @property policyUntrusted True when the active scope's trust policy trusts the timestamp's trust
 *   anchor, a certificate of the trust store, as a certificate authority only; the reason is the
 *   last entry of [errors].
 * @property errors Validation errors.
 * @property warnings Validation warnings.
 * @property infos Informational messages.
 * @property qualificationErrors eIDAS qualification errors.
 * @property qualificationWarnings eIDAS qualification warnings.
 * @property qualificationInfos eIDAS qualification informational messages.
 * @property chain The TSA certificate's full chain (leaf-first), each entry parsed into titled
 *   detail sections; empty when the chain was not available.
 */
@Serializable
data class JsonTimestampReport(
    val timestampId: String,
    val type: String,
    val indication: String,
    val subIndication: String?,
    val productionTime: String?,
    val qualification: String?,
    val tsaSubjectDN: String?,
    val euLotlBacked: Boolean,
    val policyUntrusted: Boolean,
    val errors: List<String>,
    val warnings: List<String>,
    val infos: List<String>,
    val qualificationErrors: List<String>,
    val qualificationWarnings: List<String>,
    val qualificationInfos: List<String>,
    val chain: List<JsonCertificateChainLink>,
)
