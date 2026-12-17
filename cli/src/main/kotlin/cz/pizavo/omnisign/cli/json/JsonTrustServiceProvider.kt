package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a trust service provider of a draft of `config tl build show`.
 *
 * @property tradeName The provider's trade name, or `null` when it has none.
 * @property infoUrl The URL of the provider's information, empty when not set.
 * @property address The provider's address, or `null` when not set, which keeps the draft from
 *   compiling.
 * @property services The provider's services; the draft does not compile while this is empty.
 */
@Serializable
data class JsonTrustServiceProvider(
	val name: String,
	val tradeName: String? = null,
	val infoUrl: String,
	val address: JsonTrustedListAddress? = null,
	val services: List<JsonTrustService> = emptyList(),
)
