package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for an operation error.
 */
@Serializable
data class JsonError(
	val message: String,
	val details: String? = null,
	val cause: String? = null,
)
