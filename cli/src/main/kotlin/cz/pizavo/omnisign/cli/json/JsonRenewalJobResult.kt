package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a single renewal job result.
 */
@Serializable
data class JsonRenewalJobResult(
	val name: String,
	val files: List<JsonRenewalFileResult> = emptyList(),
)
