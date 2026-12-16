package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the renewal status of a single file.
 */
@Serializable
data class JsonRenewalFileResult(
	val path: String,
	val status: String,
	val message: String? = null,
	val warnings: List<String> = emptyList(),
	val reason: String? = null,
)
