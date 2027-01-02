package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Save [program] as the one the daily renewal job starts, once the job has been registered for it with the run time
 * and log file of [registered], the scheduler settings as they were read before.
 *
 * Registering takes a moment, in which the CLI or another window may register the job too and save what it was
 * registered with. A program saved meanwhile therefore stays the saved one. When what is stored then is no longer
 * what the job was registered with, [register] registers it once more, as it is stored, whichever of the two was
 * the last to reach the OS scheduler.
 *
 * @param register Registers the job as the scheduler settings it gets say. It is called once the change of the
 *   configuration is made, and only with settings that name a program.
 * @return `Unit` once the configuration is saved, otherwise the error of the read or the save.
 */
internal suspend fun ConfigRepository.saveRegisteredProgram(
	program: String,
	registered: SchedulerConfig,
	register: (SchedulerConfig) -> Unit,
): OperationResult<Unit> =
	changeConfig { config ->
		val stored = config.schedulerConfig
		if (stored.cliExecutablePath == registered.cliExecutablePath || stored.cliExecutablePath.isNullOrBlank()) {
			config.copy(schedulerConfig = stored.copy(cliExecutablePath = program)).right()
		} else {
			config.right()
		}
	}.map { saved ->
		val stored = saved.schedulerConfig
		if (stored.job() != registered.copy(cliExecutablePath = program).job()) register(stored)
	}

/** What the daily renewal job is registered with: its program, its run time and its log file. */
private fun SchedulerConfig.job(): List<Any?> = listOf(cliExecutablePath, runAtHour, runAtMinute, logFilePath)
