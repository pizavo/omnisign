package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.schedulerFailureReason
import cz.pizavo.omnisign.cli.statusText
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.result.label
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import cz.pizavo.omnisign.domain.port.RenewalActivityProbe
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Reports whether the daily `omnisign renew` OS job is registered, and summarises the most recent
 * renewal run (when it ran, whether it succeeded, and any failures since the last success). A job that is registered
 * but that the user switched off is called out, with how to switch it on again, as it does not run.
 *
 * A run that began but never reported a result is called out rather than left looking like the last
 * successful one. That is what a system restart mid-batch produces, since no run record, notification
 * or job-log entry is written in that case. [RenewalActivityProbe] separates it from a run that is
 * simply still going.
 *
 * When the OS scheduler cannot be asked about the job, the command says so on stderr, still summarises the last
 * run, which it reads from a file, and ends with status 1.
 */
class ScheduleStatus : CliktCommand(name = "status"), KoinComponent {
	private val scheduler: OsSchedulerService by inject()
	private val runRecordStore: RenewalRunRecordStore by inject()
	private val activityProbe: RenewalActivityProbe by inject()

	override fun help(context: Context): String =
		"Show whether the daily automatic re-timestamping job is registered"

	override fun run() {
		val answered = printRegistration()
		printLastRun()
		if (!answered) throw ProgramResult(1)
	}

	/**
	 * Print whether the job is registered and switched on, or, when the OS scheduler cannot be asked, say so on
	 * stderr with the reason ([schedulerFailureReason]).
	 *
	 * @return Whether the OS scheduler could be asked.
	 */
	private fun printRegistration(): Boolean {
		val status = try {
			scheduler.status()
		} catch (e: Exception) {
			echo(
				"❌ Could not find out whether the daily renewal job is installed: ${schedulerFailureReason(e)}",
				err = true
			)
			return false
		}
		when (status) {
			SchedulerStatus.INSTALLED -> echo("✅ Daily renewal job is installed.")
			SchedulerStatus.SWITCHED_OFF -> {
				echo("⚠ Daily renewal job is installed but switched off, so nothing is renewed.")
				echo("   Run `omnisign schedule install`, with the options you installed it with, to switch it on.")
			}
			SchedulerStatus.NOT_INSTALLED ->
				echo("⚪ Daily renewal job is NOT installed. Run `omnisign schedule install` to set it up.")
		}
		return true
	}

	/**
	 * Print a summary of the most recent renewal run, or a note when none has been recorded yet.
	 */
	private fun printLastRun() {
		val record = runRecordStore.load()
		if (record == null) {
			echo("No renewal run has been recorded yet.")
			return
		}
		val dateFormat = loadFormatPreferences().dateFormat
		val indent = " ".repeat(3)
		echo("")
		echo("Last successful run: ${record.lastSuccessAt?.formatDateTime(dateFormat = dateFormat) ?: "never"}")
		if (record.holdsRun) {
			echo(
				"Last run: ${record.lastRunAt.formatDateTime(dateFormat = dateFormat)} — ${record.outcome.label} " +
						"(checked ${record.checked}, renewed ${record.renewed}, " +
						"skipped ${record.skipped}, errors ${record.errors})"
			)
		} else {
			echo("Last run: none has finished yet")
		}
		record.runStartedAt?.let { startedAt ->
			val started = startedAt.formatDateTime(dateFormat = dateFormat)
			if (activityProbe.isRunInFlight()) {
				echo("A renewal run has been in progress since $started.")
			} else {
				echo("⚠ The renewal run started $started never finished — it was interrupted.")
			}
		}
		if (record.warnings.isNotEmpty()) {
			echo("${record.warnings.size} warning(s):")
			record.warnings.forEach { echo("$indent- $it") }
		}
		if (record.failuresSinceSuccess > 0) {
			echo("⚠ ${record.failuresSinceSuccess} unsuccessful run(s) since the last success.")
			record.failureReason?.let { echo("${indent}reason: $it") }
			record.errorDetails.forEach { echo("$indent- ${it.statusText()}") }
		}
	}
}
