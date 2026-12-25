package cz.pizavo.omnisign.domain.model.result

/**
 * Aggregated result of a complete renewal batch run across all jobs.
 *
 * @property checked Total number of files inspected.
 * @property renewed Total number of files successfully re-timestamped (or would be, during dry-run).
 * @property skipped Total number of files the run left alone without an error. Not all of them are
 *   protected: beside the files nothing is due for yet, it counts those without a signature to renew
 *   and those that need a step their job is configured not to perform, whose deadline may be drawing
 *   near. Only the file entries of [jobs] tell the three apart.
 * @property errors Total number of files (or jobs) that encountered errors.
 * @property unrecoverable Total number of files whose preservation deadline has already passed.
 *   Deliberately outside [errors] and outside [success]: the run did its job, and reporting these as
 *   failures would stop [success] from ever being true again and keep the staleness clock from
 *   advancing over a condition nobody can fix.
 * @property unrecoverablePaths The files behind [unrecoverable], carried into the run record so the
 *   next run can tell which of them it has already reported.
 * @property lostSignatures The identifiers of the lost signatures ([LostSignature]) found, by the path of
 *   their document, carried into the run record for the same reason.
 * @property dryRun Whether this was a dry-run (no files were modified).
 * @property jobs Per-job breakdown of file outcomes.
 * @property alreadyRunning `true` when the run was skipped because another renewal process held
 *   the host-wide lock; all other counts are then zero and no files were inspected.
 * @property lockError Non-null when the run did not start because the renewal lock could not be
 *   established (its file could not be created or locked); carries the failure reason.
 * @property configError Non-null when the run did not start because the configuration could not be
 *   loaded (its file could not be read or decoded); carries the failure reason: the error's message
 *   without its closing period, then its details in parentheses, so that the notification, the log
 *   and the CLI can each end the sentence their own way. No job ran, as the jobs are part of that
 *   configuration, so the run is recorded as failed rather than as a run of no jobs.
 * @property stalenessAlert Non-null when renewal has gone too long without a successful run of every
 *   job, so the caller should raise a standing staleness notification on top of any per-job outcome —
 *   set on a completed run or a run skipped because the lock was held; `null` for dry-runs, lock
 *   failures, configuration failures, and runs that are healthy or only recently failing.
 */
data class RenewBatchResult(
    val checked: Int = 0,
    val renewed: Int = 0,
    val skipped: Int = 0,
    val errors: Int = 0,
    val unrecoverable: Int = 0,
    val unrecoverablePaths: List<String> = emptyList(),
    val lostSignatures: Map<String, List<String>> = emptyMap(),
    val dryRun: Boolean = false,
    val jobs: List<RenewJobResult> = emptyList(),
    val alreadyRunning: Boolean = false,
    val lockError: String? = null,
    val configError: String? = null,
    val stalenessAlert: StalenessAlert? = null,
) {

    /**
     * `true` when the batch completed without any errors, the lock was acquired and the
     * configuration was loaded.
     */
    val success: Boolean get() = errors == 0 && lockError == null && configError == null
}

