package cz.pizavo.omnisign.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.cli.json.JsonRenewalFileResult
import cz.pizavo.omnisign.cli.json.JsonRenewalJobResult
import cz.pizavo.omnisign.cli.json.JsonRenewalResult
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.data.service.RenewalNotifier
import cz.pizavo.omnisign.domain.model.result.RenewBatchResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.result.renewedTag
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI command that executes all configured renewal jobs (or a single named job) and takes, in place,
 * the preservation step each matched PDF needs ([RenewalReason]):
 * - a B-LTA document is re-timestamped when the certificate or an algorithm of its last timestamp
 *   expires within the job's renewal buffer;
 * - a B-LT document is sealed with an archival timestamp, which brings it to B-LTA, after its
 *   revocation data was refreshed at B-LT where that data does not cover the signature;
 * - a document below B-LT is brought up to B-LTA, unless its job declines to promote such documents
 *   (`schedule job add --no-promote`) and no archival timestamp in it is due.
 *
 * With `--dry-run` it only reports those steps, in the text output beside each file and in the JSON
 * output as its `reason`. Every JSON answer says whether it is one to a dry run.
 *
 * This command is designed to be invoked by the OS-level daily scheduled job registered via
 * `omnisign schedule install`, but can also be run manually at any time.
 *
 * The core batch logic is delegated to [RenewBatchUseCase]; this command handles
 * CLI-specific concerns: console output, JSON formatting, and OS notifications.
 * With `--quiet` the text output keeps only the files that failed or can no longer be
 * renewed and every file's warnings, each under its job's name; JSON output and the
 * notification stay complete.
 */
class Renew : CliktCommand(name = "renew"), KoinComponent {

	private val renewBatchUseCase: RenewBatchUseCase by inject()
	private val renewalNotifier: RenewalNotifier by inject()
	private val output by requireObject<OutputConfig>()

	private val jobName by option(
		"-j", "--job",
		help = "Run only the named renewal job. Runs all jobs when omitted."
	)

	private val dryRun by option(
		"--dry-run",
		help = "Report which files need renewal and the step each would take, but do not modify any file."
	).flag(default = false)

	override fun help(context: Context): String =
		"Run the configured renewal jobs and take the step each matched PDF needs, in place: re-timestamp a B-LTA " +
			"document whose timestamp is about to expire, seal a B-LT one with an archival timestamp, refreshing " +
			"revocation data that does not cover its signature first, and bring a B-B or B-T one up to B-LTA, " +
			"unless its job was added with --no-promote."

	override fun run(): Unit = runBlocking {
		val result = renewBatchUseCase(jobName = jobName, dryRun = dryRun)

		if (result == null) {
			if (output.json) {
				echo(
					cliJson.encodeToString(
						JsonRenewalResult(
							success = false,
							dryRun = dryRun,
							error = JsonError(message = "Renewal job '$jobName' not found.")
						)
					)
				)
			} else {
				echo("❌ Renewal job '$jobName' not found.", err = true)
			}
			throw ProgramResult(1)
		}

		if (result.alreadyRunning) {
			if (output.json) {
				echo(
					cliJson.encodeToString(
						JsonRenewalResult(success = true, dryRun = dryRun, alreadyRunning = true)
					)
				)
			} else if (!output.quiet) {
				echo("⏳ Another renewal run is already in progress — skipping.")
			}
			renewalNotifier.notify(result)
			return@runBlocking
		}

		if (result.lockError != null) {
			if (output.json) {
				echo(
					cliJson.encodeToString(
						JsonRenewalResult(
							success = false,
							dryRun = dryRun,
							error = JsonError(message = "Could not acquire the renewal lock: ${result.lockError}"),
						)
					)
				)
			} else {
				echo("❌ Could not acquire the renewal lock: ${result.lockError}", err = true)
			}
			renewalNotifier.notify(result)
			throw ProgramResult(1)
		}

		if (result.configError != null) {
			if (output.json) {
				echo(
					cliJson.encodeToString(
						JsonRenewalResult(
							success = false,
							dryRun = dryRun,
							error = JsonError(message = "Renewal did not start: ${result.configError}"),
						)
					)
				)
			} else {
				echo("❌ Renewal did not start: ${result.configError}", err = true)
			}
			renewalNotifier.notify(result)
			throw ProgramResult(1)
		}

		if (result.jobs.isEmpty()) {
			if (output.json) {
				echo(cliJson.encodeToString(JsonRenewalResult(success = true, dryRun = dryRun)))
			} else if (!output.quiet) {
				echo("No renewal jobs configured. Use `omnisign schedule job add` to add one.")
			}
			return@runBlocking
		}

		printResults(result)
		renewalNotifier.notify(result)

		if (result.errors > 0) throw ProgramResult(1)
	}

	/**
	 * Print per-job and per-file results to the console in human-readable or JSON format.
	 */
	private fun printResults(result: RenewBatchResult) {
		if (output.json) {
			echo(
				cliJson.encodeToString(
					JsonRenewalResult(
						success = result.success,
						checked = result.checked,
						renewed = result.renewed,
						skipped = result.skipped,
						errors = result.errors,
						unrecoverable = result.unrecoverable,
						dryRun = result.dryRun,
						jobs = result.jobs.map { job ->
							JsonRenewalJobResult(
								name = job.name,
								files = job.files.map { f ->
									JsonRenewalFileResult(
										path = f.path,
										status = f.status.name,
										message = f.message,
										warnings = f.warnings,
										reason = f.reason?.name,
									)
								},
							)
						},
					)
				)
			)
		} else {
			result.jobs.forEach(::printJob)
			if (!output.quiet) printSummary(result)
		}
	}

	/**
	 * Print [job]'s files under a line naming the job, each tagged with its outcome, with its warnings after it. A
	 * file nothing was due for has one too when a signature in it was found that can no longer be preserved.
	 *
	 * With `--quiet`, only the files that failed or can no longer be renewed ([QUIET_STATUSES]) and the warnings of
	 * all files are printed, and a job with none of them prints nothing, its name included.
	 */
	private fun printJob(job: RenewJobResult) {
		val files = if (output.quiet) job.files.filter(::keptWhenQuiet) else job.files
		if (output.quiet && files.isEmpty()) return
		echo("\n▶ Job: ${job.name}")
		if (files.isEmpty()) {
			echo("  No files matched globs.")
			return
		}
		for (f in files) {
			if (!output.quiet || f.status in QUIET_STATUSES) printOutcome(f)
			f.warnings.forEach { w -> echo("  ⚠️ ${f.path} — $w", err = true) }
		}
	}

	/** Whether `--quiet` still prints [f]: its outcome is one of [QUIET_STATUSES], or it has warnings. */
	private fun keptWhenQuiet(f: RenewFileStatus): Boolean =
		f.status in QUIET_STATUSES || f.warnings.isNotEmpty()

	/** Print [f]'s outcome on one line, on stderr when it failed and on stdout otherwise. */
	private fun printOutcome(f: RenewFileStatus) {
		val icon = when (f.status) {
			RenewFileStatus.Status.RENEWED -> "✅"
			RenewFileStatus.Status.SKIPPED,
			RenewFileStatus.Status.SKIPPED_BY_POLICY -> "✔"
			RenewFileStatus.Status.DRY_RUN -> "🔶"
			RenewFileStatus.Status.UNRECOVERABLE -> "⛔"
			RenewFileStatus.Status.ERROR,
			RenewFileStatus.Status.CONFIG_ERROR -> "❌"
		}
		val label = when (f.status) {
			RenewFileStatus.Status.RENEWED -> "${f.reason.renewedTag()} ${f.path}"
			RenewFileStatus.Status.SKIPPED -> "[SKIP]  ${f.path} — ${f.message ?: "nothing due yet"}"
			RenewFileStatus.Status.SKIPPED_BY_POLICY -> "[SKIP]  ${f.path} — ${f.message}"
			RenewFileStatus.Status.DRY_RUN -> "[DRY-RUN] ${f.reason.renewedTag()} ${f.path} — ${plannedStep(f.reason)}"
			RenewFileStatus.Status.UNRECOVERABLE -> "[TERMINAL] ${f.path} — ${f.message}"
			RenewFileStatus.Status.ERROR -> "[ERROR] ${f.path} — ${f.message}"
			RenewFileStatus.Status.CONFIG_ERROR -> "[ERROR] Configuration Error: ${f.message}"
		}
		val isError = f.status == RenewFileStatus.Status.ERROR ||
				f.status == RenewFileStatus.Status.CONFIG_ERROR
		echo("  $icon $label", err = isError)
	}

	/** What a run without `--dry-run` would do to a document for [reason], and the level that brings it to. */
	private fun plannedStep(reason: RenewalReason?): String = when (reason) {
		RenewalReason.BELOW_LT -> "would be given revocation data and an archival timestamp (→ B-LTA)"
		RenewalReason.LT_REFRESH_NEEDED ->
			"would have its revocation data refreshed (→ B-LT), then be sealed (→ B-LTA)"
		RenewalReason.LT_NOT_SEALED -> "would be sealed with an archival timestamp (→ B-LTA)"
		RenewalReason.TIMESTAMP_EXPIRING ->
			"would be re-timestamped (→ B-LTA), as the certificate of its timestamp has expired or soon will"
		RenewalReason.ALGORITHM_WEAKENING ->
			"would be re-timestamped (→ B-LTA), as an algorithm of its timestamp is not accepted or soon will not be"
		RenewalReason.SIGNATURES_BROKEN, null -> "would be renewed"
	}

	/** Print the counts of [result] in a box after the jobs' files. */
	private fun printSummary(result: RenewBatchResult) {
		echo("")
		echo("═══════════════════════════════════════════════════════════════")
		echo("                      RENEWAL SUMMARY")
		echo("═══════════════════════════════════════════════════════════════")
		echo("  Checked : ${result.checked}")
		echo("  Renewed : ${result.renewed}${if (result.dryRun) " (dry-run)" else ""}")
		echo("  Skipped : ${result.skipped}")
		echo("  Errors  : ${result.errors}")
		if (result.unrecoverable > 0) {
			echo("  Terminal: ${result.unrecoverable} (deadline passed — no further attempt can succeed)")
		}
		echo("═══════════════════════════════════════════════════════════════")
	}

	private companion object {
		/**
		 * The outcomes `--quiet` still prints: a file whose renewal failed, a job whose configuration could not be
		 * resolved, and a file whose deadline has passed, which no later run can renew.
		 */
		val QUIET_STATUSES = setOf(
			RenewFileStatus.Status.ERROR,
			RenewFileStatus.Status.CONFIG_ERROR,
			RenewFileStatus.Status.UNRECOVERABLE,
		)
	}
}
