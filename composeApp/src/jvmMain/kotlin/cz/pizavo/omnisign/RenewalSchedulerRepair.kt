package cz.pizavo.omnisign

import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.ui.viewmodel.saveRegisteredProgram
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.InvalidPathException
import kotlin.io.path.Path
import kotlin.io.path.exists

/** Logger of the step that sets the daily renewal job up again for a program that moved. */
private val logger = KotlinLogging.logger {}

/**
 * Sets the daily renewal job of the OS scheduler up again as the desktop app starts, when the program the
 * configuration saved for it, [SchedulerConfig.cliExecutablePath], no longer exists: the app was moved or
 * installed in another folder, as by an upgrade from a version that installed it elsewhere, and the job would go
 * on starting a program that is gone, so that nothing would be renewed.
 *
 * The job is registered again for [currentProgram], the program the Settings dialog would save now, with the run
 * time and log file the configuration saved, and that program is then saved in place of the one that is gone, so
 * that the next start leaves the job alone. A job the user switched off in the OS scheduler starts the new program
 * once they switch it on again, and stays off until then. Nothing changes when the saved program exists, when the
 * configuration names no program, when it has no renewal jobs or the job is not registered, when the program the app
 * runs from is not known, as under `java -jar`, or when the configuration cannot be read. A job that cannot be
 * registered, and a configuration that cannot be saved, are logged, and the app starts all the same.
 *
 * @param configRepository The configuration, which names the program the job starts.
 * @param schedulerPort The OS scheduler that keeps the job.
 * @param currentProgram The program the app runs from, as `SelfExecutableResolver` finds it, or `null` when it is
 *   not known.
 */
class RenewalSchedulerRepair(
	private val configRepository: ConfigRepository,
	private val schedulerPort: SchedulerPort,
	private val currentProgram: String?,
) {

	/**
	 * Set the daily renewal job up again for [currentProgram] when the program the configuration saved for it no
	 * longer exists, as the class describes. Asking whether the job is registered, and registering it, may start a
	 * process, so call this off the main thread.
	 */
	suspend fun repair() {
		val program = currentProgram?.trim()?.ifBlank { null } ?: return
		val config = configRepository.loadConfig().getOrNull() ?: return
		val saved = config.schedulerConfig.cliExecutablePath?.trim()?.ifBlank { null } ?: return
		if (config.renewalJobs.isEmpty() || programExists(saved)) return
		if (registerAgain(config.schedulerConfig, saved, program)) saveProgram(program, config.schedulerConfig, saved)
	}

	/**
	 * Register the daily renewal job for [program], with the run time and log file of [scheduler], when the OS
	 * scheduler has it registered now, for [saved], the program that no longer exists.
	 *
	 * @return Whether the job was registered again; `false` when it was not registered, or when asking or
	 *   registering failed, which is logged.
	 */
	private fun registerAgain(scheduler: SchedulerConfig, saved: String, program: String): Boolean {
		try {
			if (!schedulerPort.status().isSetUp) return false
			schedulerPort.install(
				cliExecutablePath = program,
				runAtHour = scheduler.runAtHour,
				runAtMinute = scheduler.runAtMinute,
				logFilePath = scheduler.logFilePath?.trim()?.ifBlank { null },
				switchOn = false,
			)
		} catch (e: Exception) {
			logger.warn(e) { "Could not set the daily renewal job up again for $program, though $saved is gone" }
			return false
		}
		logger.info { "Set the daily renewal job up again for $program, as $saved, the program it started, is gone" }
		return true
	}

	/**
	 * Save [program] as the program of the daily renewal job, in the configuration as it is now rather than as it
	 * was read before the job was registered, with the scheduler settings [registered], so that a change saved
	 * meanwhile is kept. Where that changed the job itself, as when the CLI registered it for its own program in
	 * place of [saved], which is gone, the job is registered as it is stored ([saveRegisteredProgram]). A save that
	 * fails is logged, and the next start registers the job again.
	 */
	private suspend fun saveProgram(program: String, registered: SchedulerConfig, saved: String) {
		configRepository
			.saveRegisteredProgram(program, registered) { stored ->
				registerAgain(stored, saved, stored.cliExecutablePath ?: program)
			}
			.onLeft { logger.warn { "Could not save $program as the program of the daily renewal job: ${it.message}" } }
	}

	/**
	 * Whether a file exists at [path]. A path the file system cannot take, such as one with a character Windows
	 * refuses in a file name, names none.
	 */
	private fun programExists(path: String): Boolean =
		try {
			Path(path).exists()
		} catch (_: InvalidPathException) {
			false
		}
}
