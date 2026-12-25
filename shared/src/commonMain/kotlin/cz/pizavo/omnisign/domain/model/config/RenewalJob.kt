package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import kotlinx.serialization.Serializable

/**
 * A named, persistent renewal job specifying which B-LTA PDFs to watch and how
 * aggressively to re-timestamp them.
 *
 * Renewal jobs are stored in [AppConfig.renewalJobs] and executed by the `omnisign renew`
 * CLI command, typically triggered by a daily OS-level cron job managed via`omnisign schedule`.
 *
 * @property name Unique identifier for this job.
 * @property globs Glob patterns matching PDF files to inspect on each run.
 * @property renewalBufferDays Days before the timestamp certificate expiry at which
 *   re-timestamping is triggered. Defaults to [ArchivingRepository.DEFAULT_RENEWAL_BUFFER_DAYS].
 * @property profile Named profile for TSA / revocation settings. Falls back to the active
 *   profile when null. A run reports a job whose profile, named here or active, does not exist as a
 *   configuration error and renews none of its documents, rather than renewing them under the global
 *   settings.
 * @property logFile Absolute path to an append-only log file for renewal output. No log
 *   is written when null.
 * @property notify When true (the default), the OS notification centre alerts the user about
 *   renewal failures and successful re-timestampings. Set to false for headless deployments.
 * @property backupRetention Number of timestamped `.bak` copies of the pre-renewal document to keep
 *   beside each renewed file. `0` keeps none, though a renewal still copies the document beside it
 *   until the renewed one has been written, and keeps that copy when a write in place fails part way;
 *   otherwise the oldest beyond this many are pruned after each successful renewal. They are counted per
 *   document, so where two jobs renew one, the job that keeps fewer prunes the other's older ones too.
 *   Defaults to [DEFAULT_BACKUP_RETENTION].
 * @property promoteBelowLt When true (the default), a matched document that carries no long-term
 *   validation material is brought up to B-LTA rather than left alone — enrolling a file in a
 *   preservation job is taken as asking for it to be preserved, and the chance to embed revocation
 *   data expires with the signing certificate. Set to false for a job that should only maintain
 *   documents already at B-LT or above; such files are then reported as skipped by policy, never
 *   silently ignored. It does not hold back the renewal of an archive timestamp that is due, whose
 *   protection would end otherwise. A document that has one beside a signature below B-LT is renewed
 *   whatever this says, and as an extension covers every signature, that one is brought up with it.
 */
@Serializable
data class RenewalJob(
	val name: String,
	val globs: List<String>,
	val renewalBufferDays: Int = ArchivingRepository.DEFAULT_RENEWAL_BUFFER_DAYS,
	val profile: String? = null,
	val logFile: String? = null,
	val notify: Boolean = true,
	val backupRetention: Int = DEFAULT_BACKUP_RETENTION,
	val promoteBelowLt: Boolean = true,
) {
	companion object {
		/** Default number of timestamped pre-renewal backups retained per file. */
		const val DEFAULT_BACKUP_RETENTION: Int = 3
	}
}
