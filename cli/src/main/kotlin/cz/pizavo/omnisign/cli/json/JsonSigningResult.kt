package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the result of a signing operation.
 */
@Serializable
data class JsonSigningResult(
	val success: Boolean,
	val outputFile: String? = null,
	val signatureId: String? = null,
	val signatureLevel: String? = null,
	val warnings: List<String> = emptyList(),
	val rawWarnings: List<String> = emptyList(),
	val error: JsonError? = null,
)
