package cz.pizavo.omnisign.commands

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.OsNotificationService
import cz.pizavo.omnisign.data.service.RenewalNotifier
import cz.pizavo.omnisign.domain.model.result.RenewBatchResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.koin.dsl.module

/**
 * Behavioral tests for the [Renew] command verifying stdout/stderr output,
 * exit codes, JSON mode, and notification dispatch.
 */
class RenewTest : FunSpec({

	val renewBatchUseCase: RenewBatchUseCase = mockk()
	val notificationService: OsNotificationService = mockk(relaxed = true)

	extension(
		KoinExtension(
			module {
				single { renewBatchUseCase }
				single { notificationService }
				single { RenewalNotifier(get()) }
				single<PasswordCallback> { mockk() }
			},
			mode = KoinLifecycleMode.Test
		)
	)

	beforeTest {
		clearMocks(renewBatchUseCase, notificationService)
	}

	val mixedRun = RenewBatchResult(
		checked = 7, renewed = 2, skipped = 3, errors = 2, unrecoverable = 1,
		jobs = listOf(
			RenewJobResult(
				name = "mixed",
				renewed = 2, errors = 2, unrecoverable = 1,
				files = listOf(
					RenewFileStatus("/tmp/fine.pdf", RenewFileStatus.Status.RENEWED),
					RenewFileStatus(
						"/tmp/warned.pdf", RenewFileStatus.Status.RENEWED, warnings = listOf("no revocation data"),
					),
					RenewFileStatus("/tmp/later.pdf", RenewFileStatus.Status.SKIPPED),
					RenewFileStatus("/tmp/kept.pdf", RenewFileStatus.Status.SKIPPED_BY_POLICY, message = "policy"),
					RenewFileStatus("/tmp/broken.pdf", RenewFileStatus.Status.ERROR, message = "TSA down"),
					RenewFileStatus("/tmp/late.pdf", RenewFileStatus.Status.UNRECOVERABLE, message = "deadline passed"),
					RenewFileStatus("", RenewFileStatus.Status.CONFIG_ERROR, message = "profile missing"),
				),
			),
			RenewJobResult(
				name = "calm",
				files = listOf(RenewFileStatus("/tmp/other.pdf", RenewFileStatus.Status.SKIPPED)),
			),
			RenewJobResult(name = "unmatched"),
		),
	)

	test("renew command name should be 'renew'") {
		Renew().commandName shouldBe "renew"
	}

	test("no jobs configured prints informational message") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns
			RenewBatchResult(jobs = emptyList())

		val result = Omnisign().test(listOf("renew"))

		result.output shouldContain "No renewal jobs configured"
		result.statusCode shouldBe 0
	}

	test("successful renewal prints summary") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = 2, renewed = 1, skipped = 1, errors = 0,
			jobs = listOf(
				RenewJobResult(
					name = "archive",
					renewed = 1,
					files = listOf(
						RenewFileStatus("/tmp/a.pdf", RenewFileStatus.Status.RENEWED),
						RenewFileStatus("/tmp/b.pdf", RenewFileStatus.Status.SKIPPED),
					),
				)
			),
		)

		val result = Omnisign().test(listOf("renew"))

		result.output shouldContain "RENEWAL SUMMARY"
		result.output shouldContain "Checked : 2"
		result.output shouldContain "Renewed : 1"
		result.output shouldNotContain "Terminal:"
		result.statusCode shouldBe 0
	}

	test("tags each renewed file by the step it took, as the job log does") {
		val renewed = mapOf(
			"/tmp/signed.pdf" to RenewalReason.BELOW_LT,
			"/tmp/stale.pdf" to RenewalReason.LT_REFRESH_NEEDED,
			"/tmp/unsealed.pdf" to RenewalReason.LT_NOT_SEALED,
			"/tmp/aging.pdf" to RenewalReason.TIMESTAMP_EXPIRING,
			"/tmp/weak.pdf" to RenewalReason.ALGORITHM_WEAKENING,
		)
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = renewed.size, renewed = renewed.size,
			jobs = listOf(
				RenewJobResult(
					name = "archive",
					renewed = renewed.size,
					files = renewed.map { (path, reason) ->
						RenewFileStatus(path, RenewFileStatus.Status.RENEWED, reason = reason)
					},
				)
			),
		)

		val result = Omnisign().test(listOf("renew"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "[PROMOTED] /tmp/signed.pdf"
		result.stdout shouldContain "[REFRESHED] /tmp/stale.pdf"
		result.stdout shouldContain "[PROMOTED] /tmp/unsealed.pdf"
		result.stdout shouldContain "[RENEWED] /tmp/aging.pdf"
		result.stdout shouldContain "[RENEWED] /tmp/weak.pdf"
	}

	test("errors in renewal result in exit code 1") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = 1, renewed = 0, skipped = 0, errors = 1,
			jobs = listOf(
				RenewJobResult(
					name = "job1",
					errors = 1,
					files = listOf(
						RenewFileStatus("/tmp/fail.pdf", RenewFileStatus.Status.ERROR, message = "TSA down"),
					),
				)
			),
		)

		val result = Omnisign().test(listOf("renew"))

		result.statusCode shouldBe 1
		result.output shouldContain "Errors  : 1"
	}

	test("unknown job name prints error") {
		coEvery { renewBatchUseCase(jobName = "ghost", dryRun = false) } returns null

		val result = Omnisign().test(listOf("renew", "-j", "ghost"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "not found"
	}

	test("--json outputs structured JSON on success") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = 1, renewed = 1, skipped = 0, errors = 0,
			jobs = listOf(
				RenewJobResult(
					name = "daily",
					renewed = 1,
					files = listOf(
						RenewFileStatus("/tmp/ok.pdf", RenewFileStatus.Status.RENEWED),
					),
				)
			),
		)

		val result = Omnisign().test(listOf("--json", "renew"))

		result.output shouldContain "\"success\""
		result.output shouldContain "\"renewed\":1"
		result.statusCode shouldBe 0
	}

	test("--json writes every key of the run, its jobs and its files, also those zero, false, empty or null") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = 1, renewed = 1, skipped = 0, errors = 0,
			jobs = listOf(
				RenewJobResult(
					name = "daily",
					renewed = 1,
					files = listOf(RenewFileStatus("/tmp/ok.pdf", RenewFileStatus.Status.RENEWED)),
				),
			),
		)

		val result = Omnisign().test(listOf("--json", "renew"))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			put("checked", 1)
			put("renewed", 1)
			put("skipped", 0)
			put("errors", 0)
			put("unrecoverable", 0)
			put("dryRun", false)
			put("alreadyRunning", false)
			putJsonArray("jobs") {
				addJsonObject {
					put("name", "daily")
					putJsonArray("files") {
						addJsonObject {
							put("path", "/tmp/ok.pdf")
							put("status", "RENEWED")
							put("message", JsonNull)
							putJsonArray("warnings") {}
							put("reason", JsonNull)
						}
					}
				}
			}
			put("error", JsonNull)
		}
		result.statusCode shouldBe 0
	}

	test("--json reports a run already in progress with every key, alreadyRunning among them") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns
			RenewBatchResult(alreadyRunning = true)

		val result = Omnisign().test(listOf("--json", "renew"))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			put("checked", 0)
			put("renewed", 0)
			put("skipped", 0)
			put("errors", 0)
			put("unrecoverable", 0)
			put("dryRun", false)
			put("alreadyRunning", true)
			putJsonArray("jobs") {}
			put("error", JsonNull)
		}
		result.statusCode shouldBe 0
	}

	test("every --json answer says whether it is one to a dry run, also one of a run that did not start") {
		val finished = RenewBatchResult(jobs = listOf(RenewJobResult(name = "daily")))
		val answers = listOf(
			null,
			RenewBatchResult(alreadyRunning = true),
			RenewBatchResult(lockError = "lock file unwritable"),
			RenewBatchResult(configError = "the configuration cannot be read"),
			RenewBatchResult(jobs = emptyList()),
			finished,
		)
		for (dryRun in listOf(true, false)) {
			val told = answers.map { answer ->
				coEvery { renewBatchUseCase(jobName = "daily", dryRun = dryRun) } returns answer?.copy(dryRun = dryRun)
				val arguments = listOfNotNull("--json", "renew", "-j", "daily", "--dry-run".takeIf { dryRun })
				val result = Omnisign().test(arguments)
				Json.parseToJsonElement(result.stdout).jsonObject["dryRun"]
			}
			told shouldBe answers.map { JsonPrimitive(dryRun) }
		}
	}

	test("a dry run tells the step each file would take") {
		val reasons = listOf<RenewalReason?>(null) + (RenewalReason.entries - RenewalReason.SIGNATURES_BROKEN)
		coEvery { renewBatchUseCase(jobName = null, dryRun = true) } returns RenewBatchResult(
			checked = reasons.size, renewed = reasons.size, dryRun = true,
			jobs = listOf(
				RenewJobResult(
					name = "archive",
					renewed = reasons.size,
					files = reasons.map { reason ->
						RenewFileStatus("/tmp/$reason.pdf", RenewFileStatus.Status.DRY_RUN, reason = reason)
					},
				)
			),
		)

		val result = Omnisign().test(listOf("renew", "--dry-run"))

		result.stdout.lines().filter { "[DRY-RUN]" in it }.map { it.substringAfter("[DRY-RUN] ") } shouldBe listOf(
			"[RENEWED] /tmp/null.pdf — would be renewed",
			"[PROMOTED] /tmp/BELOW_LT.pdf — would be given revocation data and an archival timestamp (→ B-LTA)",
			"[REFRESHED] /tmp/LT_REFRESH_NEEDED.pdf — would have its revocation data refreshed (→ B-LT), then be " +
				"sealed (→ B-LTA)",
			"[PROMOTED] /tmp/LT_NOT_SEALED.pdf — would be sealed with an archival timestamp (→ B-LTA)",
			"[RENEWED] /tmp/TIMESTAMP_EXPIRING.pdf — would be re-timestamped (→ B-LTA), as the certificate of its " +
				"timestamp has expired or soon will",
			"[RENEWED] /tmp/ALGORITHM_WEAKENING.pdf — would be re-timestamped (→ B-LTA), as an algorithm of its " +
				"timestamp is not accepted or soon will not be",
		)
	}

	test("the help tells every step a run may take, and how a job declines one") {
		val help = Omnisign().test(listOf("renew", "--help")).output.replace(Regex("\\s+"), " ")

		listOf(
			"re-timestamp a B-LTA", "seal a B-LT one", "refreshing revocation data", "unless its job", "--no-promote",
		).forEach { help shouldContain it }
	}

	test("notification is sent for job with notify=true") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = 1, renewed = 1, skipped = 0, errors = 0,
			jobs = listOf(
				RenewJobResult(name = "notified", renewed = 1, errors = 0, notify = true),
			),
		)

		Omnisign().test(listOf("renew"))

		verify(atLeast = 1) { notificationService.notify(any(), any(), any()) }
	}

	test("no notification sent during dry-run") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = true) } returns RenewBatchResult(
			checked = 1, renewed = 1, skipped = 0, errors = 0, dryRun = true,
			jobs = listOf(
				RenewJobResult(name = "dry", renewed = 1, errors = 0, notify = true),
			),
		)

		val result = Omnisign().test(listOf("renew", "--dry-run"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "Renewed : 1 (dry-run)"
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("already-running run is reported and exits cleanly") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns
			RenewBatchResult(alreadyRunning = true)

		val result = Omnisign().test(listOf("renew"))

		result.output shouldContain "in progress"
		result.statusCode shouldBe 0
	}

	test("lock acquisition failure is reported as an error, notifies, and exits non-zero") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns
			RenewBatchResult(lockError = "lock file unwritable")

		val result = Omnisign().test(listOf("renew"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "lock"
		verify(exactly = 1) { notificationService.notify(any(), any(), any()) }
	}

	test("a configuration that could not be loaded is reported as an error, notifies, and exits non-zero") {
		val reason = "The configuration file /home/user/.config/omnisign/config.json cannot be read. Fix the " +
			"file, or move it elsewhere to start over from the defaults (Unexpected JSON token)"
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(configError = reason)

		val result = Omnisign().test(listOf("renew"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Renewal did not start: $reason"
		result.output shouldNotContain "No renewal jobs configured"
		verify(exactly = 1) { notificationService.notify(any(), any(), any()) }
	}

	test("without --quiet, renew prints every file of every job and the summary, failures and warnings on stderr") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns mixedRun

		val result = Omnisign().test(listOf("renew"))

		val rule = "═══════════════════════════════════════════════════════════════"
		result.statusCode shouldBe 1
		result.stdout shouldBe "\n▶ Job: mixed\n" +
			"  ✅ [RENEWED] /tmp/fine.pdf\n" +
			"  ✅ [RENEWED] /tmp/warned.pdf\n" +
			"  ✔ [SKIP]  /tmp/later.pdf — nothing due yet\n" +
			"  ✔ [SKIP]  /tmp/kept.pdf — policy\n" +
			"  ⛔ [TERMINAL] /tmp/late.pdf — deadline passed\n" +
			"\n▶ Job: calm\n" +
			"  ✔ [SKIP]  /tmp/other.pdf — nothing due yet\n" +
			"\n▶ Job: unmatched\n" +
			"  No files matched globs.\n" +
			"\n$rule\n                      RENEWAL SUMMARY\n$rule\n" +
			"  Checked : 7\n  Renewed : 2\n  Skipped : 3\n  Errors  : 2\n" +
			"  Terminal: 1 (deadline passed — no further attempt can succeed)\n" +
			"$rule\n"
		result.stderr shouldBe "  ⚠️ /tmp/warned.pdf — no revocation data\n" +
			"  ❌ [ERROR] /tmp/broken.pdf — TSA down\n" +
			"  ❌ [ERROR] Configuration Error: profile missing\n"
	}

	test("--quiet prints only failed and terminal files and the warnings of the others, each under its job") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns mixedRun

		val result = Omnisign().test(listOf("--quiet", "renew"))

		result.statusCode shouldBe 1
		result.stderr shouldBe "  ⚠️ /tmp/warned.pdf — no revocation data\n" +
			"  ❌ [ERROR] /tmp/broken.pdf — TSA down\n" +
			"  ❌ [ERROR] Configuration Error: profile missing\n"
		result.stdout shouldBe "\n▶ Job: mixed\n  ⛔ [TERMINAL] /tmp/late.pdf — deadline passed\n"
		result.output shouldContain "▶ Job: mixed\n  ⚠️ /tmp/warned.pdf"
	}

	test("the warning of a file nothing was due for is printed after it, and with --quiet under its job alone") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns RenewBatchResult(
			checked = 1, skipped = 1,
			jobs = listOf(
				RenewJobResult(
					name = "archive",
					files = listOf(
						RenewFileStatus("/tmp/a.pdf", RenewFileStatus.Status.SKIPPED, warnings = listOf("Jane lost")),
						RenewFileStatus("/tmp/b.pdf", RenewFileStatus.Status.SKIPPED),
					),
				),
			),
		)

		val result = Omnisign().test(listOf("renew"))
		val quiet = Omnisign().test(listOf("--quiet", "renew"))

		result.stdout shouldContain "  ✔ [SKIP]  /tmp/a.pdf — nothing due yet\n"
		result.stderr shouldBe "  ⚠️ /tmp/a.pdf — Jane lost\n"
		quiet.stdout shouldBe "\n▶ Job: archive\n"
		quiet.stderr shouldBe "  ⚠️ /tmp/a.pdf — Jane lost\n"
		quiet.statusCode shouldBe 0
	}

	test("--quiet prints nothing for a run that has nothing to report") {
		val runs = listOf(
			RenewBatchResult(jobs = emptyList()),
			RenewBatchResult(alreadyRunning = true),
			RenewBatchResult(
				checked = 2, renewed = 1, skipped = 1,
				jobs = listOf(
					RenewJobResult(
						name = "calm",
						renewed = 1,
						files = listOf(
							RenewFileStatus("/tmp/fine.pdf", RenewFileStatus.Status.RENEWED),
							RenewFileStatus("/tmp/later.pdf", RenewFileStatus.Status.SKIPPED),
						),
					),
					RenewJobResult(name = "unmatched"),
				),
			),
		)
		for (run in runs) {
			coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns run

			val result = Omnisign().test(listOf("--quiet", "renew"))

			result.output shouldBe ""
			result.statusCode shouldBe 0
		}
	}

	test("--quiet leaves the --json output of renew complete") {
		coEvery { renewBatchUseCase(jobName = null, dryRun = false) } returns mixedRun
		val complete = Omnisign().test(listOf("--json", "renew"))

		val result = Omnisign().test(listOf("--json", "--quiet", "renew"))

		result.stdout shouldBe complete.stdout
		result.stdout shouldContain "\"path\":\"/tmp/fine.pdf\""
		result.statusCode shouldBe 1
	}
})
