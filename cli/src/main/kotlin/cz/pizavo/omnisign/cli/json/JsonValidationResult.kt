package cz.pizavo.omnisign.cli.json

import cz.pizavo.omnisign.domain.model.validation.json.JsonValidationReport
import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the result of a validation operation — a thin CLI envelope around the
 * shared [JsonValidationReport]. On success [report] carries the validation data and [error] is null;
 * on failure [report] is null and [error] describes what went wrong, so stdout stays parseable JSON
 * either way. The desktop and server surface failures through the UI and HTTP status instead, which
 * is why the shared report itself carries no `success`/`error` fields.
 *
 * @property success Whether the operation ran to completion — distinct from the signatures' verdict,
 *   which lives in [report]'s `overallResult`.
 * @property report The validation report; null when the operation failed.
 * @property rawReportPath Absolute path the raw DSS report was written to, when `--report-out` was given.
 * @property error Operation-level failure detail; null on success.
 */
@Serializable
data class JsonValidationResult(
	val success: Boolean,
	val report: JsonValidationReport? = null,
	val rawReportPath: String? = null,
	val error: JsonError? = null,
)
