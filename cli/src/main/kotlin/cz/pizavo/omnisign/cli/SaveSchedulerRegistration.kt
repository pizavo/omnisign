package cz.pizavo.omnisign.cli

import arrow.core.getOrElse
import arrow.core.left
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Store the program, run time and log file the daily renewal job was registered with in the configuration, as
 * a save in the desktop app's Settings stores those it registers the job with, so that the configuration the two
 * apps share names what the job runs. The desktop app shows the run time and log file in its Settings, and as it
 * starts it sets the job up again for itself only when the program the configuration names is gone, so that it
 * leaves a job the CLI registered alone while the CLI is where it was.
 *
 * The values go into the configuration as [ConfigRepository.loadConfig] reads it now, and the scheduler's other
 * settings, such as the staleness warning's, are kept. A configuration that cannot be read is not saved at all:
 * [ConfigRepository.getCurrentConfig] would stand the defaults in for it in a process that has read nothing yet,
 * and saving those would replace every profile, renewal job and setting the file holds.
 *
 * @param cliExecutablePath The program the job starts, stored as [SchedulerConfig.cliExecutablePath].
 * @param runAtHour The hour of the day the job runs at.
 * @param runAtMinute The minute of the hour the job runs at.
 * @param logFilePath The log file the job appends to, or `null` when it was registered without one.
 * @return `Unit` once the configuration is saved, otherwise the error of the read or the save, as when the
 *   configuration file cannot be read or is read-only.
 */
suspend fun ConfigRepository.saveSchedulerRegistration(
	cliExecutablePath: String,
	runAtHour: Int,
	runAtMinute: Int,
	logFilePath: String?,
): OperationResult<Unit> {
	val current = loadConfig().getOrElse { return it.left() }
	return saveConfig(
		current.copy(
			schedulerConfig = current.schedulerConfig.copy(
				cliExecutablePath = cliExecutablePath,
				runAtHour = runAtHour,
				runAtMinute = runAtMinute,
				logFilePath = logFilePath,
			),
		),
	)
}
