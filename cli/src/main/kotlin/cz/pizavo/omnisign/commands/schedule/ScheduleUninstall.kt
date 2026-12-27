package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.schedulerFailureReason
import cz.pizavo.omnisign.data.service.OsSchedulerService
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Removes the daily `omnisign renew` OS job if it exists.
 *
 * [OsSchedulerService.uninstall] fails where systemd or launchd goes on running the job, or systemd may do so but
 * cannot be asked. It does not report any other refusal, as the OS scheduler refuses to remove a job that is not
 * there too. So the command asks whether the job is installed before and after: it says that it removed the job only
 * when the job was there and is gone, and that it was not installed when there was none. A job the user switched off is
 * there, and is removed like any other. Leftovers of a job whose timer systemd cannot read, which counts as not
 * installed, are removed all the same.
 *
 * A job that is still there, still loaded or perhaps still loaded afterwards, as when the account may not remove it,
 * and an OS scheduler that cannot be reached or a file of the job that cannot be deleted, end the command with
 * status 1 after one sentence on stderr that says so.
 */
class ScheduleUninstall : CliktCommand(name = "uninstall"), KoinComponent {
	private val scheduler: OsSchedulerService by inject()
	
	override fun help(context: Context): String =
		"Remove the daily automatic re-timestamping job from the OS scheduler"
	
	override fun run() {
		val (wasInstalled, isStillInstalled) = try {
			val installedBefore = scheduler.status().isSetUp
			scheduler.uninstall()
			installedBefore to scheduler.status().isSetUp
		} catch (e: Exception) {
			failToRemove(schedulerFailureReason(e))
		}
		if (isStillInstalled) failToRemove("the OS scheduler refused, and the job is still installed")
		echo(if (wasInstalled) "✅ Daily renewal job removed." else "⚪ Daily renewal job was not installed.")
	}

	/**
	 * End the command with status 1 after saying on stderr that the job could not be removed, and why.
	 *
	 * @param reason Why, to follow a colon.
	 */
	private fun failToRemove(reason: String): Nothing {
		echo("❌ The daily renewal job could not be removed: $reason", err = true)
		throw ProgramResult(1)
	}
}
