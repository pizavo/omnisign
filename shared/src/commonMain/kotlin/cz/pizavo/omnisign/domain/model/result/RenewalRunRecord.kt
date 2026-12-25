package cz.pizavo.omnisign.domain.model.result

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Persisted status of the most recent renewal batch run, surfaced by the CLI `schedule status`
 * command and the desktop scheduler section so a silently failing or stalled scheduler becomes
 * visible.
 *
 * Only real runs update the run-status fields: dry-runs and runs skipped because another run already
 * held the host-wide lock never change [outcome], the counts, [lastRunAt] or [firstRunAt]. A
 * lock-skipped run may still stamp [lastStaleNotifiedAt] when renewal has gone too long without a
 * success, so a persistently held lock is surfaced rather than silently ignored.
 *
 * @property lastRunAt When the most recent run finished.
 * @property outcome Outcome of the most recent run.
 * @property checked Files inspected in the most recent run.
 * @property renewed Files re-timestamped in the most recent run.
 * @property skipped Files the most recent run left alone without an error: those nothing was due for
 *   yet, those without a signature to renew, and those that need a step their job is configured not to
 *   perform. The record does not tell the three apart, so a run that skipped every file does not mean
 *   that every file is protected.
 * @property errors Files that failed in the most recent run.
 * @property unrecoverable Files whose preservation deadline had already passed in the most recent
 *   run. Recorded apart from [errors] so they neither mark the run unsuccessful nor hold back
 *   [lastSuccessAt], which would leave the staleness alert firing for ever over something no run can
 *   fix.
 * @property failureReason Why the run could not start, when [outcome] is [RenewalRunOutcome.FAILED]
 *   (the lock could not be acquired, or the configuration could not be loaded); `null` otherwise.
 * @property unrecoverablePaths Files found past their preservation deadline and reported, by the most
 *   recent run or by an earlier one when no run has checked them since: a run of one job checks no
 *   other job's files, and a run that could not start checks none. Carried forward so the next run
 *   can tell a newly terminal document from one it has already reported, and notify only about the
 *   former: a condition nobody can act on must be raised once, not every day for as long as the file
 *   sits in the job's globs.
 * @property lostSignatures The lost signatures ([LostSignature]) found and reported in documents that
 *   renewal goes on with, as their identifiers by the document's path, carried forward like
 *   [unrecoverablePaths] so that each is reported once. Empty in a record written by a version that did
 *   not have it.
 * @property errorDetails Errors from the most recent run, each naming its job: one per file that failed,
 *   and one per job whose configuration could not be used.
 * @property warnings Distinct user-friendly warning summaries emitted during the most recent run.
 * @property jobs Per-job rollup of the most recent run.
 * @property lastSuccessAt When the most recent successful run of every job finished, carried forward
 *   across later failures and across runs of one job among several, which cannot tell whether the
 *   jobs they left out still fail; `null` if no run of every job has ever succeeded.
 * @property firstRunAt When the first recorded run began, which the staleness alert measures from
 *   while [lastSuccessAt] is `null`, so that a setup whose runs have all failed since it was set up is
 *   flagged too. Set once and carried forward unchanged. A record written by a version that did not
 *   have it reads it as `null`, and the next real run sets it, so on an upgraded installation the
 *   clock starts at the first run after the upgrade rather than at once. Such a version also drops it
 *   whenever its run rewrites the record, which the CLI and the desktop app share, so the JVM store
 *   keeps it in a file of its own too, which those versions never touch.
 * @property failuresSinceSuccess Non-successful runs since [lastSuccessAt]: 0 after a successful run
 *   of every job, and left as it was by a successful run of one job among several.
 * @property lastStaleNotifiedAt When the staleness notification was last raised — measured as
 *   wall-clock time since [lastSuccessAt], or since [firstRunAt] while there is none — so it re-fires
 *   at most once per [cz.pizavo.omnisign.domain.model.config.SchedulerConfig.stalenessThresholdDays]
 *   while renewal stays stale; `null` when none is outstanding (including after a successful run of
 *   every job resets it).
 * @property runStartedAt When the run currently in flight began, or `null` when no run is under way.
 *   Written before the batch starts and cleared by the record it writes when it finishes, so a value
 *   that survives means that run never finished. A run that could not take the lock carries it on, as
 *   it belongs to another run. This is the only way an interrupted run can be
 *   noticed at all, since a killed process cannot report its own death and every other failure channel
 *   — this record, the OS notification, the job log — is produced only after the batch returns.
 *   Telling "still running" from "died" additionally needs
 *   [cz.pizavo.omnisign.domain.port.RenewalActivityProbe].
 * @property consecutiveInterruptions How many runs in a row have been killed before finishing, reset
 *   by any run that completes and left as it was by one that could not take the lock. Counted apart
 *   from [failuresSinceSuccess], which a completed run that merely failed also increments: a machine
 *   shutting down mid-batch every night is a different problem from a document that keeps erroring,
 *   and only the first is invisible to every other channel.
 */
@Serializable
data class RenewalRunRecord(
    val lastRunAt: Instant,
    val outcome: RenewalRunOutcome,
    val checked: Int = 0,
    val renewed: Int = 0,
    val skipped: Int = 0,
    val errors: Int = 0,
    val unrecoverable: Int = 0,
    val unrecoverablePaths: List<String> = emptyList(),
    val failureReason: String? = null,
    val errorDetails: List<RenewalRunError> = emptyList(),
    val warnings: List<String> = emptyList(),
    val jobs: List<RenewalRunJobSummary> = emptyList(),
    val lastSuccessAt: Instant? = null,
    val firstRunAt: Instant? = null,
    val failuresSinceSuccess: Int = 0,
    val lastStaleNotifiedAt: Instant? = null,
    val runStartedAt: Instant? = null,
    val consecutiveInterruptions: Int = 0,
    val lostSignatures: Map<String, List<String>> = emptyMap(),
) {

    /**
     * Whether the record holds a run, one that finished or one the next run found killed, rather than
     * only the [runStartedAt] marker that the first run on a fresh installation saves before it begins.
     * That marker needs a record to live in, so the rest of such a record is filler: [lastRunAt] is when
     * the run began, and [outcome] reads [RenewalRunOutcome.INTERRUPTED] with no interruption counted in
     * [consecutiveInterruptions], a pairing no recorded run has. A status shows such a record as no run
     * finished yet, never as an interrupted run.
     */
    val holdsRun: Boolean
        get() = outcome != RenewalRunOutcome.INTERRUPTED || consecutiveInterruptions > 0
}
