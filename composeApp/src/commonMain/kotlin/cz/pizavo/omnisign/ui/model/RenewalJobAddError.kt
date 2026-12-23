package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.Composable
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Why the settings form did not add a renewal job.
 *
 * The form keeps it as locale-agnostic data; the UI turns it into a localized message via [resolve].
 */
sealed interface RenewalJobAddError {
	/** A renewal job named [jobName] already exists. */
	data class JobAlreadyExists(val jobName: String) : RenewalJobAddError

	/** The job has no glob pattern. */
	data object GlobRequired : RenewalJobAddError

	/** The buffer days are not a whole number greater than zero. */
	data object BufferDaysInvalid : RenewalJobAddError

	/** The number of backups to keep is not zero or a greater whole number. */
	data object BackupsInvalid : RenewalJobAddError

	/** The path of the log file is not absolute. */
	data object LogFileNotAbsolute : RenewalJobAddError
}

/**
 * Resolve this renewal-job-add error to its localized, human-readable message.
 */
@Composable
fun RenewalJobAddError.resolve(): String = when (this) {
	is RenewalJobAddError.JobAlreadyExists -> stringResource(Res.string.renewaloffer_job_already_exists, jobName)
	RenewalJobAddError.GlobRequired -> stringResource(Res.string.renewaljobs_error_glob_required)
	RenewalJobAddError.BufferDaysInvalid -> stringResource(Res.string.renewaljobs_error_buffer_days_invalid)
	RenewalJobAddError.BackupsInvalid -> stringResource(Res.string.renewaljobs_error_backups_invalid)
	RenewalJobAddError.LogFileNotAbsolute -> stringResource(Res.string.renewaljobs_error_log_file_not_absolute)
}
