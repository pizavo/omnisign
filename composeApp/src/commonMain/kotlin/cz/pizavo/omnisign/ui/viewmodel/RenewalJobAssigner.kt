package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.ui.model.RenewalJobAssignment
import cz.pizavo.omnisign.ui.model.RenewalJobOfferState
import cz.pizavo.omnisign.ui.model.RenewalOfferError
import cz.pizavo.omnisign.ui.platform.renewalGlobSelects
import kotlin.coroutines.cancellation.CancellationException

/**
 * Shared helper that builds [RenewalJobOfferState], checks existing job coverage,
 * and persists renewal job assignments.
 *
 * Used by both [SigningViewModel] and [TimestampViewModel] to avoid duplicating
 * the renewal job offer logic.
 *
 * A job assigned here also brings the OS scheduler into existence when it is missing (see
 * [installScheduler]). Without that, a user who only ever assigns jobs from the signing and
 * extension dialogs — the flow the offer is designed to encourage — accumulates renewal jobs that
 * nothing ever runs, because the only other place that installs the scheduler is saving the settings
 * dialog. A scheduler the user switched off stays off, and the assignment says so
 * ([RenewalJobAssignment.schedulerSwitchedOff]), as nothing runs the job until they switch it on again.
 *
 * @param configRepository Repository for reading and saving the application configuration.
 * @param schedulerPort Port for managing the OS-level daily renewal job; `null` on a platform that
 *   registers none, where assignment simply persists the job.
 * @param autoDetectedExecutablePath Absolute path of the running executable when it could be
 *   detected. `null` under `java -jar` and when run from a build tool, where
 *   [SchedulerConfig.cliExecutablePath] is the only path available.
 */
class RenewalJobAssigner(
	private val configRepository: ConfigRepository,
	private val schedulerPort: SchedulerPort? = null,
	private val autoDetectedExecutablePath: String? = null,
) {

	/**
	 * Build a [RenewalJobOfferState] for the given output file by reading the
	 * current [AppConfig] and checking whether any existing job already covers
	 * the file via glob matching. That check reads the file system (see
	 * [findCoveringJob]), and asking about the scheduler that runs such a job may
	 * start a process, so callers run this off the main thread.
	 *
	 * @param outputFile Absolute path to the saved output file, at whatever level it was signed or
	 *   extended.
	 * @return A fully populated offer state ready for display.
	 */
	suspend fun buildOfferState(
		outputFile: String,
	): RenewalJobOfferState {
		val appConfig = configRepository.getCurrentConfig()
		val jobs = appConfig.renewalJobs.values.toList()
		val profiles = appConfig.profiles.keys.toList()
		val activeProfile = appConfig.activeProfile
		val covering = findCoveringJob(outputFile, jobs)
		return RenewalJobOfferState(
			outputFile = outputFile,
			existingJobs = jobs,
			availableProfiles = profiles,
			activeProfile = activeProfile,
			coveringJob = covering,
			schedulerSwitchedOff = covering != null && schedulerStatus() == SchedulerStatus.SWITCHED_OFF,
		)
	}

	/**
	 * Add the output file to an existing renewal job and persist, written as a glob that names that file
	 * alone ([literalRenewalGlob]), so that a `[` or `{` in its path is not read as a wildcard.
	 *
	 * @param jobName Name of the existing job.
	 * @param outputFile Absolute path to the file to add.
	 * @return The assignment to that job once the configuration is saved; otherwise
	 *   [RenewalOfferError.JobNotFound] when no job has that name, or [RenewalOfferError.SaveFailed] with the
	 *   reason the configuration could not be read or saved.
	 */
	suspend fun assignToExistingJob(
		jobName: String,
		outputFile: String,
	): Either<RenewalOfferError, RenewalJobAssignment> {
		val appConfig = loadedConfig().getOrElse { return it.left() }
		val job = appConfig.renewalJobs[jobName] ?: return RenewalOfferError.JobNotFound(jobName).left()
		val updatedJob = job.copy(globs = job.globs + literalRenewalGlob(outputFile))
		val updatedJobs = appConfig.renewalJobs + (jobName to updatedJob)
		return save(appConfig.copy(renewalJobs = updatedJobs), jobName)
	}

	/**
	 * Create a new renewal job with the output file as the initial glob and persist.
	 *
	 * @param job The new renewal job to create (must include the output file in [RenewalJob.globs]).
	 * @return The assignment to the created job once the configuration is saved; otherwise
	 *   [RenewalOfferError.JobAlreadyExists] when a job has that name already, or
	 *   [RenewalOfferError.SaveFailed] with the reason the configuration could not be read or saved.
	 */
	suspend fun createNewJob(job: RenewalJob): Either<RenewalOfferError, RenewalJobAssignment> {
		val appConfig = loadedConfig().getOrElse { return it.left() }
		if (appConfig.renewalJobs.containsKey(job.name)) {
			return RenewalOfferError.JobAlreadyExists(job.name).left()
		}
		val updatedJobs = appConfig.renewalJobs + (job.name to job)
		return save(appConfig.copy(renewalJobs = updatedJobs), job.name)
	}

	/**
	 * The stored configuration for an assignment to change, or [RenewalOfferError.SaveFailed] with the reason it
	 * cannot be read. [ConfigRepository.getCurrentConfig] would stand the defaults in for it, and saving those with
	 * the job added could replace every profile, job and setting the file holds.
	 */
	private suspend fun loadedConfig(): Either<RenewalOfferError, AppConfig> =
		configRepository.loadConfig().mapLeft { RenewalOfferError.SaveFailed(it.localizableText()) }

	/**
	 * Save [updated] and, only once it is saved, bring the OS scheduler into existence where it is missing
	 * ([installScheduler]), so that a save that failed neither reports the job as assigned nor registers a
	 * task for it.
	 *
	 * An already-registered scheduler is left untouched rather than re-registered, so repeated
	 * assignments do not rewrite the OS entry. Its schedule and log file therefore keep whatever the
	 * settings dialog last set, which is where they are owned, and the program the configuration names
	 * stays as it is. One the user switched off is left alone as well, and the assignment tells so.
	 *
	 * @param updated The configuration with the renewal job added or changed.
	 * @param jobName The name of that job.
	 * @return The assignment to [jobName] once the configuration is saved, or
	 *   [RenewalOfferError.SaveFailed] with the reason the save failed.
	 */
	private suspend fun save(updated: AppConfig, jobName: String): Either<RenewalOfferError, RenewalJobAssignment> =
		configRepository.saveConfig(updated).fold(
			ifLeft = { RenewalOfferError.SaveFailed(it.localizableText()).left() },
			ifRight = {
				val status = schedulerStatus()
				if (status == SchedulerStatus.NOT_INSTALLED) installScheduler(updated.schedulerConfig)
				RenewalJobAssignment(jobName, schedulerSwitchedOff = status == SchedulerStatus.SWITCHED_OFF).right()
			},
		)

	/**
	 * Whether the OS scheduler has the daily renewal job registered, and whether the user switched it off
	 * there, as [SchedulerPort.status] tells, or `null` without a [schedulerPort] and when asking fails, so
	 * that nothing is registered or said on a guess.
	 */
	@Suppress("SwallowedException")
	private fun schedulerStatus(): SchedulerStatus? =
		try {
			schedulerPort?.status()
		} catch (_: Exception) {
			null
		}

	/**
	 * Register the OS-level daily renewal job, which is not registered yet, and then save the program it
	 * was registered with ([saveExecutablePath]), as a save in the settings dialog does.
	 *
	 * Assignment adds a job and never removes one, so the condition that would justify an uninstall — the
	 * last job being deleted — cannot arise here; that direction stays with the settings dialog, which
	 * reconciles both ways against the whole configuration.
	 *
	 * Skipped entirely when no executable path can be determined — the case that arises under
	 * `java -jar` and when running from a build tool. Installing would need a path to invoke daily and
	 * there is none, so nothing is registered and the settings dialog goes on reporting the scheduler
	 * as not installed, which is the truth.
	 *
	 * A failure is deliberately swallowed: the job has already been persisted and is not worth undoing
	 * over a scheduler that could not be registered, the settings dialog reports the real status
	 * either way, and saving it reconciles. This mirrors how [SettingsViewModel] treats its own
	 * uninstall call. A scheduler that could not be registered saves no program either.
	 *
	 * @param schedulerConfig The persisted scheduler settings, for the fallback executable path and
	 *   the schedule to register.
	 */
	@Suppress("SwallowedException")
	private suspend fun installScheduler(schedulerConfig: SchedulerConfig) {
		val port = schedulerPort ?: return
		val executablePath = autoDetectedExecutablePath
			?: schedulerConfig.cliExecutablePath?.trim()?.ifBlank { null }
			?: return
		try {
			port.install(
				cliExecutablePath = executablePath,
				runAtHour = schedulerConfig.runAtHour,
				runAtMinute = schedulerConfig.runAtMinute,
				logFilePath = schedulerConfig.logFilePath?.trim()?.ifBlank { null },
				switchOn = false,
			)
		} catch (_: Exception) {
			return
		}
		saveExecutablePath(executablePath)
	}

	/**
	 * Save [executablePath] as the program the daily renewal job starts, [SchedulerConfig.cliExecutablePath],
	 * as a save in the settings dialog stores the program it registers the job with. The desktop app checks
	 * that program as it starts and registers the job again when the program is gone, as after an upgrade
	 * moved the app, which it can tell only from a program the configuration names.
	 *
	 * The program goes into the configuration as [ConfigRepository.loadConfig] reads it now rather than
	 * as it was before the job was registered, so that a change saved meanwhile is kept. A configuration
	 * that cannot be read is not saved at all: [ConfigRepository.getCurrentConfig] would stand the last
	 * configuration read, or the defaults, in for it, and saving those could undo a change saved
	 * meanwhile or replace the whole file. A read or save that fails, or throws, is ignored, as a
	 * scheduler that could not be registered is: the job is assigned and registered either way. Only a
	 * cancellation goes on to the caller.
	 */
	@Suppress("SwallowedException")
	private suspend fun saveExecutablePath(executablePath: String) {
		try {
			val current = configRepository.loadConfig().getOrNull() ?: return
			configRepository.saveConfig(
				current.copy(schedulerConfig = current.schedulerConfig.copy(cliExecutablePath = executablePath)),
			)
		} catch (e: CancellationException) {
			throw e
		} catch (_: Exception) {
		}
	}

	companion object {

		/**
		 * Find a renewal job that already covers the given file.
		 *
		 * A job is considered covering when at least one of its glob patterns
		 * selects the file the way a renewal run selects the files it renews
		 * ([renewalGlobSelects]), so the offer is skipped only for a file the job's
		 * runs will pick up. Buffer days and profile are intentionally not
		 * checked — coverage means the file **will be processed** by the job,
		 * regardless of which settings it uses.
		 *
		 * Paths are compared as the run reaches them, through the file system:
		 * letter case is ignored on Windows, so that drive-letter differences
		 * (e.g. `C:` vs `c:`) do not cause false negatives, and counts where the
		 * run tells `SCAN.PDF` from `scan.pdf`. As the check reads the file
		 * system, callers run it off the main thread.
		 *
		 * @param filePath Absolute path to the file to check.
		 * @param jobs All currently configured renewal jobs.
		 * @return The first matching job, or `null` if no job covers the file.
		 */
		fun findCoveringJob(
			filePath: String,
			jobs: List<RenewalJob>,
		): RenewalJob? = jobs.firstOrNull { job ->
			job.globs.any { glob -> renewalGlobSelects(glob, filePath) }
		}
	}
}

