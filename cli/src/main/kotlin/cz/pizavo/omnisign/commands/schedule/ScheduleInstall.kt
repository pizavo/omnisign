package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import cz.pizavo.omnisign.cli.saveSchedulerRegistration
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.data.service.SelfExecutableResolver
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Registers (or replaces) the daily `omnisign renew` OS job.
 *
 * The CLI executable path is resolved automatically from the current process.  When the
 * process was launched via `java -jar`, the path cannot be determined unambiguously and
 * `--cli-path` must be supplied explicitly.
 *
 * Once the job is registered, the program, run time and log file it was registered with are stored
 * in the configuration the desktop app shares ([saveSchedulerRegistration]), as a save in the
 * desktop app's Settings stores them, so that the desktop app shows them and leaves the job alone
 * while that program is where it was. A configuration that cannot be read is left as it is, and
 * one that cannot be read or saved, such as a read-only one, leaves the job registered, with a
 * warning on stderr.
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

	private val cliPath by option(
		"--cli-path",
		help = "Absolute path to the omnisign binary. Auto-detected when omitted (may fail for java -jar invocations)."
	)
	
	private val hour by option(
		"--hour",
		help = "Hour of day (0-23) at which the daily job runs. Default: 2"
	).int().default(2)
	
	private val minute by option(
		"--minute",
		help = "Minute (0-59) at which the daily job runs. Default: 0"
	).int().default(0)
	
	private val logFile by option(
		"--log-file",
		help = "Absolute path to an append-only log file for renewal run output."
	)
	
	override fun help(context: Context): String =
		"Register the daily automatic re-timestamping job with the OS scheduler"
	
	override fun run(): Unit = runBlocking {
		val resolvedCliPath = cliPath ?: selfExecutableResolver.resolve()
		if (resolvedCliPath == null) {
			echo(
				"❌ Could not auto-detect the CLI executable path.\n" +
						"Please supply it explicitly with --cli-path.",
				err = true
			)
			throw ProgramResult(1)
		}
		
		try {
			scheduler.install(
				cliExecutablePath = resolvedCliPath,
				runAtHour = hour,
				runAtMinute = minute,
				logFilePath = logFile,
			)
		} catch (e: Exception) {
			echo(e.message ?: "Failed to install the renewal scheduler.", err = true)
			throw ProgramResult(1)
		}
		val stored = configRepository.saveSchedulerRegistration(resolvedCliPath, hour, minute, logFile)

		echo("✅ Daily renewal job installed.")
		echo("   Binary : $resolvedCliPath")
		echo("   Time   : %02d:%02d".format(hour, minute))
		logFile?.let { echo("   Log    : $it") }
		stored.onLeft { error ->
			echo("$NOT_STORED_WARNING: ${error.message}", err = true)
			error.details?.let { echo("   Details: $it", err = true) }
		}
		if (scheduler.needsLingering()) echo(LINGERING_WARNING, err = true)
	}

	companion object {
		/**
		 * The start of the warning printed when the job is registered but the configuration could not be saved
		 * with its program, run time and log file; the reason follows.
		 */
		private const val NOT_STORED_WARNING =
			"⚠️  The job is installed, but its program, run time and log file could not be saved " +
				"in the configuration"

		/** The warning printed when the job stops running while the user is logged out. */
		private const val LINGERING_WARNING =
			"⚠️  The job runs only while you are logged in: systemd stops your user services when\n" +
				"   your last session ends, so a run missed while you are logged out waits for your\n" +
				"   next login. To keep it running while you are logged out, as on a server, enable\n" +
				"   lingering for your account, or ask an administrator to:\n" +
				"     loginctl enable-linger \$USER"
	}
}

