package cz.pizavo.omnisign.domain.model.result

/**
 * Signals that renewal has gone too long without a successful run of every job, so the caller can raise
 * a single standing "renewal needs attention" notification on top of any per-run outcome. The run that
 * raises it may have succeeded itself, when it left other jobs out ([jobsLeftOut]).
 *
 * Produced only when a scheduled run actually executes — a completed run, or one skipped because the
 * lock was held — never at start-up, so a machine that was merely powered off is not mistaken for a
 * stalled renewal (and a successful run of every job resets it). Staleness is wall-clock time since
 * [RenewalRunRecord.lastSuccessAt], or since [RenewalRunRecord.firstRunAt] while no run has succeeded,
 * so time the machine was off counts toward it — by design, since the renewal buffer expires in real
 * time and a prompt warning leaves the most time to react.
 *
 * @property daysWithoutSuccess Whole days since a run of every job last succeeded, or since the first run
 *   when none ever has, for the notification body.
 * @property jobsLeftOut The configured jobs that the run raising this left out, as a run of one job among
 *   several does. They are the ones to look at after such a run succeeded. Empty for a run of every job
 *   and for a run that was skipped.
 */
data class StalenessAlert(
    val daysWithoutSuccess: Int,
    val jobsLeftOut: List<String> = emptyList(),
)
