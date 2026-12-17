package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the output of `config tl build list`.
 */
@Serializable
data class JsonTrustedListDraftList(
	val success: Boolean,
	val drafts: List<JsonTrustedListDraftSummary> = emptyList(),
	val error: JsonError? = null,
)
