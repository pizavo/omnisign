package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the output of `config tl build show`.
 *
 * @property draft The draft shown, or `null` when it could not be read.
 */
@Serializable
data class JsonTrustedListDraftResult(
	val success: Boolean,
	val draft: JsonTrustedListDraft? = null,
	val error: JsonError? = null,
)
