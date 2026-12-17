package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a trusted list draft of `config tl build list`.
 *
 * @property schemeOperatorName The scheme operator's name, empty when not set.
 * @property trustServiceProviderCount How many trust service providers the draft lists.
 */
@Serializable
data class JsonTrustedListDraftSummary(
	val name: String,
	val territory: String,
	val schemeOperatorName: String,
	val trustServiceProviderCount: Int,
)
