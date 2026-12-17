package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the output of `algorithms encryption list`.
 */
@Serializable
data class JsonEncryptionAlgorithmList(
	val success: Boolean,
	val algorithms: List<JsonEncryptionAlgorithm> = emptyList(),
	val error: JsonError? = null,
)
