package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.RenewBatchResult
import cz.pizavo.omnisign.domain.port.RenewalAlertSink
import java.text.MessageFormat
import java.util.Locale
import java.util.ResourceBundle

/**
 * Turns a [RenewBatchResult] into OS notifications: a single run-wide notification when the renewal
 * lock could not be acquired (so the run never started), otherwise one notification per job that
 * requested them — giving the CLI `renew` command and the desktop headless renewal a single,
 * consistently-branded source for the lock-failure / partial-failure / failure / completion ladder.
 *
 * Nothing is sent for a dry-run, for a job that opted out of notifications, or for a job where
 * nothing actionable happened (every file was skipped). The lock-failure notification is the one
 * exception to the per-job opt-in: since no job ran, it always fires — a renewal subsystem that
 * cannot even start is a run-wide failure rather than a per-job outcome. The staleness notification
 * (carried in [RenewBatchResult.stalenessAlert]) is likewise run-wide: it fires on top of any
 * per-job outcome when no run of every job has succeeded for too long, gated by its own setting rather
 * than the per-job opt-in. A run of one job may raise it although it succeeded, so it says only that,
 * and names the jobs the run left out.
 *
 * A job that found documents past their preservation deadline raises a second notification on top of
 * its outcome one, in the same way the staleness alert does — the two say different things and one
 * must not hide the other. It counts only the *newly* terminal documents
 * ([RenewJobResult.newlyUnrecoverable][cz.pizavo.omnisign.domain.model.result.RenewJobResult.newlyUnrecoverable]):
 * the condition cannot be acted on and cannot change, so repeating it every night would train the
 * user to ignore it. The same goes for signatures lost in documents renewal goes on with
 * ([RenewJobResult.newlyLostSignatures][cz.pizavo.omnisign.domain.model.result.RenewJobResult.newlyLostSignatures]),
 * which a notification of their own announces.
 *
 * Titles and bodies are resolved from the `renewal-notifications` resource bundle in the locale
 * supplied by [localeProvider], so a Czech- or Slovak-configured run shows its text in that language
 * while any other locale falls back to the English base bundle.
 *
 * @property notificationService The platform OS-notification sink.
 * @property localeProvider Supplies the locale used to resolve the message bundle. Evaluated on each
 *   [notify] call so a late [Locale.setDefault] — e.g. from the persisted UI language in the headless
 *   renewal entry point — is honored. Defaults to the JVM default locale.
 */
class RenewalNotifier(
	private val notificationService: OsNotificationService,
	private val localeProvider: () -> Locale = { Locale.getDefault() },
) : RenewalAlertSink {

	/**
	 * Raise the [NotificationUrgency.CRITICAL] notification for runs that keep being killed before
	 * they finish.
	 *
	 * Implemented here rather than in a sink of its own so that every renewal notification resolves
	 * its wording from the same bundle. Unlike the rest, this one is called from inside the run: the
	 * result it would otherwise travel in never reaches a caller when the run is killed.
	 *
	 * @param consecutive How many runs in a row have now been killed before finishing.
	 */
	override fun runsKeepBeingInterrupted(consecutive: Int) {
		val messages = renewalNotificationTexts(localeProvider())
		notificationService.notify(
			title = messages.format("interrupted.title"),
			body = messages.format("interrupted.body", consecutive),
			urgency = NotificationUrgency.CRITICAL,
		)
	}

	/**
	 * Fire OS notifications summarising [result].
	 *
	 * A dry-run notifies nothing, since no files were changed. When the run never started because the
	 * renewal lock could not be acquired ([RenewBatchResult.lockError]), a single
	 * [NotificationUrgency.CRITICAL] lock-failure notification is sent and no per-job notifications
	 * follow — this fires regardless of any job's opt-in, since nothing ran. The same holds, with a
	 * configuration-failure notification, when the configuration that holds the jobs could not be
	 * loaded ([RenewBatchResult.configError]). Otherwise, for each job
	 * that requested notifications, a single notification is sent: a [NotificationUrgency.CRITICAL]
	 * partial-failure note when some files renewed but others errored, a [NotificationUrgency.CRITICAL]
	 * failure note when only errors occurred, or a [NotificationUrgency.NORMAL] completion note when
	 * files renewed cleanly. A job in which every file was skipped produces no notification. Finally,
	 * when [result] carries a [RenewBatchResult.stalenessAlert], an additional
	 * [NotificationUrgency.CRITICAL] staleness notification is sent — independently of the per-job
	 * notifications above — warning that no run of every job has succeeded for too long, with the jobs
	 * this run left out, up to [LEFT_OUT_JOBS_NAMED] of them.
	 *
	 * @param result The aggregated outcome of a renewal batch run.
	 */
	fun notify(result: RenewBatchResult) {
		if (result.dryRun) return
		val messages = renewalNotificationTexts(localeProvider())
		if (result.lockError != null) {
			notificationService.notify(
				title = messages.format("lockError.title"),
				body = messages.format("lockError.body", result.lockError),
				urgency = NotificationUrgency.CRITICAL,
			)
			return
		}
		if (result.configError != null) {
			notificationService.notify(
				title = messages.format("configError.title"),
				body = messages.format("configError.body", result.configError),
				urgency = NotificationUrgency.CRITICAL,
			)
			return
		}
		for (job in result.jobs) {
			if (!job.notify) continue
			when {
				job.errors > 0 && job.renewed > 0 -> notificationService.notify(
					title = messages.format("partialFailure.title", job.name),
					body = messages.format("partialFailure.body", job.renewed, job.errors),
					urgency = NotificationUrgency.CRITICAL,
				)

				job.errors > 0 -> notificationService.notify(
					title = messages.format("failure.title", job.name),
					body = messages.format("failure.body", job.errors),
					urgency = NotificationUrgency.CRITICAL,
				)

				job.renewed > 0 -> notificationService.notify(
					title = messages.format("complete.title", job.name),
					body = messages.format("complete.body", job.renewed),
					urgency = NotificationUrgency.NORMAL,
				)
			}
		}
		for (job in result.jobs) {
			if (!job.notify) continue
			if (job.newlyUnrecoverable > 0) {
				notificationService.notify(
					title = messages.format("unrecoverable.title", job.name),
					body = messages.format("unrecoverable.body", job.newlyUnrecoverable),
					urgency = NotificationUrgency.CRITICAL,
				)
			}
			if (job.newlyLostSignatures > 0) {
				notificationService.notify(
					title = messages.format("lostSignatures.title", job.name),
					body = messages.format("lostSignatures.body", job.newlyLostSignatures),
					urgency = NotificationUrgency.CRITICAL,
				)
			}
		}
		result.stalenessAlert?.let { alert ->
			notificationService.notify(
				title = messages.format("stale.title"),
				body = if (alert.jobsLeftOut.isEmpty()) {
					messages.format("stale.body", alert.daysWithoutSuccess)
				} else {
					messages.format(
						"stale.leftOut.body",
						alert.daysWithoutSuccess,
						alert.jobsLeftOut.joinToString(limit = LEFT_OUT_JOBS_NAMED, truncated = "…"),
					)
				},
				urgency = NotificationUrgency.CRITICAL,
			)
		}
	}

	/**
	 * Resolve the [key] entry of this bundle and interpolate [args] into its `{0}`, `{1}`, …
	 * placeholders via [MessageFormat].
	 *
	 * @param key The message key to look up.
	 * @param args Positional arguments substituted into the message's placeholders.
	 */
	private fun ResourceBundle.format(key: String, vararg args: Any): String =
		MessageFormat.format(getString(key), *args)

	private companion object {
		/** How many of the jobs a run left out the staleness notification names, so that it stays readable. */
		const val LEFT_OUT_JOBS_NAMED = 5
	}
}
