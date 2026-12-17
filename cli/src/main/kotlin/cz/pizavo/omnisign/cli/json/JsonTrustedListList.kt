package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the output of `config tl list`.
 *
 * @property profile The profile whose trusted lists are listed, or `null` for those of the global
 *   configuration.
 */
@Serializable
data class JsonTrustedListList(
	val success: Boolean,
	val profile: String? = null,
	val trustedLists: List<JsonTrustedList> = emptyList(),
	val error: JsonError? = null,
)
