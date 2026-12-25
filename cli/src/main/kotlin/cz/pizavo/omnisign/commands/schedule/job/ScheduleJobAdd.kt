package cz.pizavo.omnisign.commands.schedule.job

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.belowLtText
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.toStoredPath
import cz.pizavo.omnisign.data.util.absoluteGlobExample
import cz.pizavo.omnisign.data.util.absolutizeGlob
import cz.pizavo.omnisign.data.util.isAbsoluteGlobRoot
import cz.pizavo.omnisign.data.util.isParseableGlob
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.usecase.ManageRenewalJobsUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Add or replace a RenewalJob in the configuration.
 *
 * A relative glob or log file is stored as the absolute one it names in the directory the command runs in
 * ([absolutizeGlob], [toStoredPath]), since the OS scheduler runs the job in a directory of its own.
 */
class ScheduleJobAdd : CliktCommand(name = "add"), KoinComponent {
	private val manageJobs: ManageRenewalJobsUseCase by inject()
	
	private val name by argument(help = "Unique name for this renewal job")
	private val globs by option(
		"-g", "--glob",
		help = "Glob pattern matching PDF files to watch; a relative pattern (e.g. ./*.pdf) is " +
				"resolved against the current directory and stored as an absolute one. " +
				"Can be specified multiple times."
	).multiple(required = true)
	private val bufferDays by option(
		"-b", "--buffer-days",
		help = "Days before timestamp certificate expiry at which re-timestamping is triggered. " +
				"Default: ${ArchivingRepository.DEFAULT_RENEWAL_BUFFER_DAYS}"
	).int().default(ArchivingRepository.DEFAULT_RENEWAL_BUFFER_DAYS)
	private val backups by option(
		"-B", "--backups",
		help = "Number of timestamped pre-renewal .bak copies to keep per file. With 0 none is kept, though " +
				"a renewal still copies the file beside it until the renewed one has been written. " +
				"Default: ${RenewalJob.DEFAULT_BACKUP_RETENTION}"
	).int().default(RenewalJob.DEFAULT_BACKUP_RETENTION)
	private val profile by option(
		"--profile",
		help = "Named configuration profile to use for TSA and revocation settings."
	)
	private val logFile by option(
		"--log-file",
		help = "Path to an append-only log file for this job's renewal output; a relative one is read from the " +
				"current directory and stored as an absolute one."
	).path(canBeDir = false)
	private val noNotify by option(
		"--no-notify",
		help = "Disable OS desktop notifications for this job. Recommended for headless server deployments."
	).flag(default = false)
	private val noPromote by option(
		"--no-promote",
		help = "Do not bring matched documents that carry no long-term validation material (B-B, B-T) " +
				"up to B-LTA; only maintain those already at B-LT or above. Such files are then reported " +
				"as skipped by policy, unless an archival timestamp in them is due, which is renewed all " +
				"the same. Note that the chance to add that material expires with the signing certificate " +
				"and cannot be recovered afterwards."
	).flag(default = false)
	
	override fun help(context: Context): String = "Add or replace a renewal job"
	
	override fun run(): Unit = runBlocking {
		val resolvedGlobs = globs.map { absolutizeGlob(it) }
		val nonAbsolute = resolvedGlobs.filterNot { isAbsoluteGlobRoot(it) }
		if (nonAbsolute.isNotEmpty()) {
			echo("❌ Renewal globs must be absolute paths; rejected: ${nonAbsolute.joinToString()}", err = true)
			echo("Example: ${absoluteGlobExample()}", err = true)
			throw ProgramResult(1)
		}
		val malformed = resolvedGlobs.filterNot { isParseableGlob(it) }
		if (malformed.isNotEmpty()) {
			echo("❌ Renewal globs must be valid glob patterns; rejected: ${malformed.joinToString()}", err = true)
			echo(
				"Check that every '[' and '{' is closed, or write '[[]' or '[{]' for one that is part of a name. " +
					"Example: ${absoluteGlobExample()}",
				err = true,
			)
			throw ProgramResult(1)
		}
		globs.zip(resolvedGlobs)
			.filter { (original, resolved) -> original != resolved }
			.forEach { (original, resolved) -> echo("Resolved relative glob '$original' to '$resolved'") }
		val storedLogFile = logFile?.toStoredPath()
		val job = RenewalJob(
			name = name,
			globs = resolvedGlobs,
			renewalBufferDays = bufferDays,
			profile = profile,
			logFile = storedLogFile,
			notify = !noNotify,
			backupRetention = backups,
			promoteBelowLt = !noPromote,
		)
		manageJobs.upsert(job).fold(
			ifLeft = { failWith(it, "Failed to save job") },
			ifRight = {
				echo("Renewal job '$name' saved.")
				echo("   Globs        : ${resolvedGlobs.joinToString()}")
				echo("   Buffer days  : $bufferDays")
				echo("   Backups      : $backups")
				echo("   Below B-LT   : ${job.belowLtText()}")
				echo("   Notify       : ${!noNotify}")
				profile?.let { p -> echo("   Profile      : $p") }
				storedLogFile?.let { l -> echo("   Log file     : $l") }
			}
		)
	}
}

