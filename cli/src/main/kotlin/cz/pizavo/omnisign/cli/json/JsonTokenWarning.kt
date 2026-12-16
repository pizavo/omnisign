package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a per-token warning within a certificate listing.
 */
@Serializable
data class JsonTokenWarning(
	val tokenId: String,
	val tokenName: String,
	val message: String,
	val details: String? = null,
)
