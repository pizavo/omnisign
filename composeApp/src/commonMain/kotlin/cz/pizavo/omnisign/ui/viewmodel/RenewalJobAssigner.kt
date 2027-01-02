package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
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
 * @param configRepository Repository for reading and changing the application configuration.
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
	): Either<RenewalOfferError, RenewalJobAssignment> =
		changeJobs(jobName) { jobs ->
			val job = jobs[jobName] ?: return@changeJobs RenewalOfferError.JobNotFound(jobName).left()
			val updatedJob = job.copy(globs = job.globs + literalRenewalGlob(outputFile))
			(jobs + (jobName to updatedJob)).right()
		}

	/**
	 * Create a new renewal job with the output file as the initial glob and persist.
	 *
	 * @param job The new renewal job to create (must include the output file in [RenewalJob.globs]).
	 * @return The assignment to the created job once the configuration is saved; otherwise
	 *   [RenewalOfferError.JobAlreadyExists] when a job has that name already, or
	 *   [RenewalOfferError.SaveFailed] with the reason the configuration could not be read or saved.
	 */
	suspend fun createNewJob(job: RenewalJob): Either<RenewalOfferError, RenewalJobAssignment> =
		changeJobs(job.name) { jobs ->
			if (jobs.containsKey(job.name)) {
				RenewalOfferError.JobAlreadyExists(job.name).left()
			} else {
				(jobs + (job.name to job)).right()
			}
		}

	/**
	 * Have [change] make the new renewal jobs from the stored ones and save them, in one change of the
	 * configuration, and, only once they are saved, bring the OS scheduler into existence where it is missing
	 * ([installScheduler]), so that a save that failed neither reports the job as assigned nor registers a
	 * task for it. The scheduler, which may start a process, is asked only once the change is made. An error
	 * of [change] is none of the configuration's, so it is kept aside while the change of the configuration is
	 * refused.
	 *
	 * An already-registered scheduler is left untouched rather than re-registered, so repeated
	 * assignments do not rewrite the OS entry. Its schedule and log file therefore keep whatever the
	 * settings dialog last set, which is where they are owned, and the program the configuration names
	 * stays as it is. One the user switched off is left alone as well, and the assignment tells so.
	 *
	 * @param jobName The name of the job that is added or changed.
	 * @param change Makes the new jobs from the stored ones, or returns the error that refuses the change.
	 * @return The assignment to [jobName] once the configuration is saved, the error of [change], or
	 *   [RenewalOfferError.SaveFailed] with the reason the configuration could not be read or saved.
	 */
	private suspend fun changeJobs(
		jobName: String,
		change: (Map<String, RenewalJob>) -> Either<RenewalOfferError, Map<String, RenewalJob>>,
	): Either<RenewalOfferError, RenewalJobAssignment> {
		var refusal: RenewalOfferError? = null
		return configRepository.changeConfig { appConfig ->
			change(appConfig.renewalJobs).fold(
				ifLeft = {
					refusal = it
					ConfigurationError.saveFailed().left()
				},
				ifRight = { jobs -> appConfig.copy(renewalJobs = jobs).right() },
			)
		}.fold(
			ifLeft = { (refusal ?: RenewalOfferError.SaveFailed(it.localizableText())).left() },
			ifRight = { saved ->
				val status = schedulerStatus()
				if (status == SchedulerStatus.NOT_INSTALLED) installScheduler(saved.schedulerConfig)
				RenewalJobAssignment(jobName, schedulerSwitchedOff = status == SchedulerStatus.SWITCHED_OFF).right()
			},
		)
	}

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
			port.register(executablePath, schedulerConfig)
		} catch (_: Exception) {
			return
		}
		saveExecutablePath(executablePath, schedulerConfig, port)
	}

	/** Register the daily renewal job for [program], at the time and with the log file of [scheduler]. */
	private fun SchedulerPort.register(program: String, scheduler: SchedulerConfig) {
		install(
			cliExecutablePath = program,
			runAtHour = scheduler.runAtHour,
			runAtMinute = scheduler.runAtMinute,
			logFilePath = scheduler.logFilePath?.trim()?.ifBlank { null },
			switchOn = false,
		)
	}

	/**
	 * Save [executablePath] as the program the daily renewal job starts, [SchedulerConfig.cliExecutablePath],
	 * as a save in the settings dialog stores the program it registers the job with. The desktop app checks
	 * that program as it starts and registers the job again when the program is gone, as after an upgrade
	 * moved the app, which it can tell only from a program the configuration names.
	 *
	 * The program goes into the configuration that is stored now rather than as it was in [registered], before
	 * the job was registered, so that a change saved meanwhile is kept, and where that changed the job itself,
	 * [port] registers it as it is stored ([saveRegisteredProgram]). A change that fails, or throws, is
	 * ignored, as a scheduler that could not be registered is: the job is assigned and registered either way.
	 * Only a cancellation goes on to the caller.
	 */
	@Suppress("SwallowedException")
	private suspend fun saveExecutablePath(executablePath: String, registered: SchedulerConfig, port: SchedulerPort) {
		try {
			configRepository.saveRegisteredProgram(executablePath, registered) { stored ->
				port.register(stored.cliExecutablePath ?: executablePath, stored)
			}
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

