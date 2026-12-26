package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import cz.pizavo.omnisign.cli.ScheduleInstallOptions
import cz.pizavo.omnisign.cli.saveSchedulerRegistration
import cz.pizavo.omnisign.cli.schedulerNotStoredWarning
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.data.service.SelfExecutableResolver
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Registers (or replaces) the daily `omnisign renew` OS job.
 *
 * The CLI executable path is resolved automatically from the current process.  When the
 * process was launched via `java -jar`, the path cannot be determined unambiguously and
 * `--cli-path` must be supplied explicitly.  An option whose value would make a job that fails, such
 * as an hour of 24 or a program that does not exist, is refused before anything is registered or
 * stored, and a relative path is made absolute ([ScheduleInstallOptions]).
 *
 * Running the command asks for the job, so one the user had switched off is switched on again, and the command
 * says so.
 *
 * Once the job is registered, the program, run time and log file it was registered with are stored
 * in the configuration the desktop app shares ([saveSchedulerRegistration]), as a save in the
 * desktop app's Settings stores them, so that the desktop app shows them and leaves the job alone
 * while that program is where it was. A configuration that cannot be read is left as it is, and
 * one that cannot be read or saved, such as a read-only one, leaves the job registered, with a
 * warning on stderr ([schedulerNotStoredWarning]) that says why, that the desktop app may then
 * register the job again for itself the next time it starts, and that `schedule install` should be
 * run again once the configuration can be saved.
 *
 * A warning on stderr also says when the job stops running while the user is logged out, as a
 * systemd user timer does where lingering is off for the user's account
 * ([OsSchedulerService.needsLingering]), and how to keep it running. A server the job is set up on
 * over SSH would otherwise renew nothing from the moment the user logs out until they log in again.
 */
class ScheduleInstall : CliktCommand(name = "install"), KoinComponent {
	private val scheduler: OsSchedulerService by inject()
	private val selfExecutableResolver: SelfExecutableResolver by inject()
	private val configRepository: ConfigRepository by inject()

	private val options by ScheduleInstallOptions()

	override fun help(context: Context): String =
		"Register the daily automatic re-timestamping job with the OS scheduler"
	
	override fun run(): Unit = runBlocking {
		val resolvedCliPath = options.cliPath ?: selfExecutableResolver.resolve()
		if (resolvedCliPath == null) {
			echo(
				"❌ Could not auto-detect the CLI executable path.\n" +
						"Please supply it explicitly with --cli-path.",
				err = true
			)
			throw ProgramResult(1)
		}
		
		val wasSwitchedOff = isSwitchedOff()
		try {
			scheduler.install(
				cliExecutablePath = resolvedCliPath,
				runAtHour = options.hour,
				runAtMinute = options.minute,
				logFilePath = options.logFile,
				switchOn = true,
			)
		} catch (e: Exception) {
			echo(e.message ?: "Failed to install the renewal scheduler.", err = true)
			throw ProgramResult(1)
		}
		val stored = configRepository.saveSchedulerRegistration(
			cliExecutablePath = resolvedCliPath,
			runAtHour = options.hour,
			runAtMinute = options.minute,
			logFilePath = options.logFile,
		)

		echo("✅ Daily renewal job installed.")
		if (wasSwitchedOff) echo("   The job was switched off and is now switched on again.")
		echo("   Binary : $resolvedCliPath")
		echo("   Time   : %02d:%02d".format(options.hour, options.minute))
		options.logFile?.let { echo("   Log    : $it") }
		stored.onLeft { echo(schedulerNotStoredWarning(it), err = true) }
		if (scheduler.needsLingering()) echo(LINGERING_WARNING, err = true)
	}

	/**
	 * Whether the job is registered but the user switched it off. Where the OS scheduler cannot be asked, nothing is
	 * said about it, and registering the job says why that fails.
	 */
	private fun isSwitchedOff(): Boolean =
		try {
			scheduler.status() == SchedulerStatus.SWITCHED_OFF
		} catch (_: Exception) {
			false
		}

	companion object {
		/** The warning printed when the job stops running while the user is logged out. */
		private const val LINGERING_WARNING =
			"⚠️  The job runs only while you are logged in: systemd stops your user services when\n" +
				"   your last session ends, so a run missed while you are logged out waits for your\n" +
				"   next login. To keep it running while you are logged out, as on a server, enable\n" +
				"   lingering for your account, or ask an administrator to:\n" +
				"     loginctl enable-linger \$USER"
	}
}

