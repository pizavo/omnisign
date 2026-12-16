package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the result of a timestamp/extension operation.
 */
@Serializable
data class JsonExtensionResult(
	val success: Boolean,
	val outputFile: String? = null,
	val newLevel: String? = null,
	val warnings: List<String> = emptyList(),
	val rawWarnings: List<String> = emptyList(),
	val error: JsonError? = null,
)
