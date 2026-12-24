package cz.pizavo.omnisign.domain.usecase

import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository

/**
 * Use case for managing named [RenewalJob] entries stored in [cz.pizavo.omnisign.domain.model.config.AppConfig].
 *
 * A change is built on the configuration [ConfigRepository.loadConfig] reads, so when the stored one cannot be
 * read, nothing is saved and the read's error is returned.
 */
class ManageRenewalJobsUseCase(
	private val configRepository: ConfigRepository,
) {
	/**
	 * Insert or replace a renewal job, named by its name without the whitespace around it.
	 *
	 * The job is refused, and nothing saved, when that name is blank; when its renewal buffer is under a day, as
	 * a run would then renew a document only once the certificate of its last timestamp had expired, too late to
	 * extend its archive; when it keeps a negative number of backups; or when it names a profile that does not
	 * exist, as each of its runs would then fail.
	 *
	 * @param job The job to add or update.
	 * @return Unit on success, or a [ConfigurationError]: [ConfigurationError.InvalidConfiguration] for a job it
	 *   refuses, or the error of a save that failed.
	 */
	suspend fun upsert(job: RenewalJob): OperationResult<Unit> {
		val name = job.name.trim()
		val current = configRepository.loadConfig().getOrElse { return it.left() }
		val refusal = when {
			name.isEmpty() -> ConfigurationError.renewalJobNameBlank()
			job.renewalBufferDays < 1 -> ConfigurationError.renewalJobBufferDaysInvalid(name, job.renewalBufferDays)
			job.backupRetention < 0 -> ConfigurationError.renewalJobBackupsInvalid(name, job.backupRetention)
			job.profile != null && job.profile !in current.profiles -> ConfigurationError.profileNotFound(job.profile)
			else -> null
		}
		if (refusal != null) return refusal.left()
		val updated = current.copy(renewalJobs = current.renewalJobs + (name to job.copy(name = name)))
		return configRepository.saveConfig(updated)
	}
	
	/**
	 * Remove a renewal job by name.
	 *
	 * @param name The job name to remove.
	 * @return Unit on success, or [ConfigurationError.InvalidConfiguration] if the job does not exist.
	 */
	suspend fun remove(name: String): OperationResult<Unit> {
		val current = configRepository.loadConfig().getOrElse { return it.left() }
		if (!current.renewalJobs.containsKey(name)) {
			return ConfigurationError.renewalJobNotFound(name).left()
		}
		val updated = current.copy(renewalJobs = current.renewalJobs - name)
		return configRepository.saveConfig(updated)
	}
	
	/**
	 * Retrieve a single renewal job by name.
	 *
	 * @param name The job name to look up.
	 * @return The [RenewalJob] on success, [ConfigurationError.InvalidConfiguration] if not found, or the
	 *   error of a configuration that cannot be read.
	 */
	suspend fun get(name: String): OperationResult<RenewalJob> {
		val current = configRepository.loadConfig().getOrElse { return it.left() }
		return current.renewalJobs[name]?.right()
			?: ConfigurationError.renewalJobNotFound(name).left()
	}
	
	/**
	 * List all configured renewal jobs.
	 *
	 * @return Map of job name to [RenewalJob], or an error if the configuration cannot be read.
	 */
	suspend fun list(): OperationResult<Map<String, RenewalJob>> =
		configRepository.loadConfig().map { it.renewalJobs }
}

