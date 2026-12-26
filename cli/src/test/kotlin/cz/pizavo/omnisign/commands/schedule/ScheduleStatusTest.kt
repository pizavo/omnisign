package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.port.RenewalActivityProbe
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import org.koin.dsl.module
import java.io.IOException
import kotlin.time.Instant

/**
 * Behavioral tests for `schedule status`: it tells whether the job is installed, or installed but switched off, with
 * how to switch it on, and summarises the last run, and when the OS scheduler cannot be asked, it says so on stderr,
 * still summarises the last run, and ends with status 1.
 *
 * The OS scheduler, the run record and the probe of a running renewal are mocks, so no test asks about a real job
 * or reads a real record. The dates are not checked, as they follow the date format of the machine's user.
 */
class ScheduleStatusTest : FunSpec({

	val scheduler: OsSchedulerService = mockk()
	val runRecordStore: RenewalRunRecordStore = mockk()
	val activityProbe: RenewalActivityProbe = mockk()
	val ranAt = Instant.parse("2026-08-13T02:00:00Z")

	extension(
		KoinExtension(
			module {
				single { scheduler }
				single { runRecordStore }
				single { activityProbe }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(scheduler, runRecordStore, activityProbe)
		every { activityProbe.isRunInFlight() } returns false
		every { runRecordStore.load() } returns RenewalRunRecord(
			lastRunAt = ranAt,
			outcome = RenewalRunOutcome.SUCCESS,
			checked = 42,
			renewed = 3,
			skipped = 39,
			lastSuccessAt = ranAt,
		)
	}

	val lastRun = "(checked 42, renewed 3, skipped 39, errors 0)"

	test("status tells whether the job is installed and summarises the last run") {
		val answers = mapOf(
			SchedulerStatus.INSTALLED to "✅ Daily renewal job is installed.",
			SchedulerStatus.NOT_INSTALLED to
				"⚪ Daily renewal job is NOT installed. Run `omnisign schedule install` to set it up.",
		)
		for ((status, answer) in answers) {
			every { scheduler.status() } returns status

			val result = Omnisign().test(listOf("schedule", "status"))

			result.statusCode shouldBe 0
			result.stdout.lines().first() shouldBe answer
			result.stdout shouldContain lastRun
			result.stderr shouldBe ""
		}
	}

	test("status says of a job that is switched off that nothing is renewed and how to switch it on") {
		every { scheduler.status() } returns SchedulerStatus.SWITCHED_OFF

		val result = Omnisign().test(listOf("schedule", "status"))

		result.statusCode shouldBe 0
		result.stdout.lines().take(2) shouldBe listOf(
			"⚠ Daily renewal job is installed but switched off, so nothing is renewed.",
			"   Run `omnisign schedule install`, with the options you installed it with, to switch it on.",
		)
		result.stdout shouldContain lastRun
		result.stderr shouldBe ""
	}

	test("status still summarises the last run when the OS scheduler cannot be asked, and ends with status 1") {
		every { scheduler.status() } throws IOException("Cannot run program \"schtasks\"")

		val result = Omnisign().test(listOf("schedule", "status"))

		result.statusCode shouldBe 1
		result.stderr.trim() shouldBe "❌ Could not find out whether the daily renewal job is installed: " +
			"Cannot run program \"schtasks\""
		result.stdout shouldContain "Last successful run: "
		result.stdout shouldContain lastRun
	}

	test("status says that no run is recorded, also when the OS scheduler cannot be asked") {
		every { scheduler.status() } throws IOException("Cannot run program \"schtasks\"")
		every { runRecordStore.load() } returns null

		val result = Omnisign().test(listOf("schedule", "status"))

		result.statusCode shouldBe 1
		result.stdout.trim() shouldBe "No renewal run has been recorded yet."
	}
})
