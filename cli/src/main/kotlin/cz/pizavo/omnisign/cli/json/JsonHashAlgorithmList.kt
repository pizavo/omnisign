package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the output of `algorithms hash list`.
 *
 * @property recommended The names of the recommended algorithms whose expiration date has not passed.
 */
@Serializable
data class JsonHashAlgorithmList(
	val success: Boolean,
	val algorithms: List<JsonHashAlgorithm> = emptyList(),
	val recommended: List<String> = emptyList(),
	val error: JsonError? = null,
)
