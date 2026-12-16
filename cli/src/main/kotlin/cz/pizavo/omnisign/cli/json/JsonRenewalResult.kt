package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the result of a renewal run.
 */
@Serializable
data class JsonRenewalResult(
	val success: Boolean,
	val checked: Int = 0,
	val renewed: Int = 0,
	val skipped: Int = 0,
	val errors: Int = 0,
	val unrecoverable: Int = 0,
	val dryRun: Boolean = false,
	val alreadyRunning: Boolean = false,
	val jobs: List<JsonRenewalJobResult> = emptyList(),
	val error: JsonError? = null,
)
