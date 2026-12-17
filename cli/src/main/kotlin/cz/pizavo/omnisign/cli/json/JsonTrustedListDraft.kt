package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a trusted list draft of `config tl build show`.
 *
 * A text field the draft has not set yet is an empty string, as the draft holds it.
 *
 * @property schemeOperatorAddress The scheme operator's address, or `null` when not set, which keeps
 *   the draft from compiling.
 * @property statusDeterminationApproach The ETSI status determination approach URI.
 * @property historicalInformationPeriod How many days of service history the list keeps.
 */
@Serializable
data class JsonTrustedListDraft(
	val name: String,
	val territory: String,
	val schemeName: String,
	val schemeInformationUri: String,
	val schemeOperatorName: String,
	val schemeOperatorAddress: JsonTrustedListAddress? = null,
	val statusDeterminationApproach: String,
	val historicalInformationPeriod: Int,
	val trustServiceProviders: List<JsonTrustServiceProvider> = emptyList(),
)
