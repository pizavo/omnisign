package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder
import org.koin.dsl.module
import java.io.IOException
import java.nio.file.AccessDeniedException

/**
 * Behavioral tests for `schedule uninstall`: it says that it removed the job only when the job was installed and no
 * longer is, and ends with status 1 and one sentence on stderr when the OS scheduler keeps the job or cannot be
 * started, or a file of the job cannot be deleted. How an exception reads is in
 * [SchedulerFailureReasonTest][cz.pizavo.omnisign.cli.SchedulerFailureReasonTest].
 *
 * The OS scheduler is a mock, so no test asks about or removes a real job.
 */
class ScheduleUninstallTest : FunSpec({

	val scheduler: OsSchedulerService = mockk()

	extension(KoinExtension(module { single { scheduler } }, mode = KoinLifecycleMode.Test))

	beforeTest {
		clearMocks(scheduler)
		every { scheduler.uninstall() } just runs
	}

	test("uninstall removes a job that is switched off like any other") {
		every { scheduler.status() } returnsMany listOf(SchedulerStatus.SWITCHED_OFF, SchedulerStatus.NOT_INSTALLED)

		val result = Omnisign().test(listOf("schedule", "uninstall"))

		result.statusCode shouldBe 0
		result.stdout.trim() shouldBe "✅ Daily renewal job removed."
		verify(exactly = 1) { scheduler.uninstall() }
	}

	test("uninstall says that it removed a job that was installed and is gone") {
		every { scheduler.status() } returnsMany listOf(SchedulerStatus.INSTALLED, SchedulerStatus.NOT_INSTALLED)

		val result = Omnisign().test(listOf("schedule", "uninstall"))

		result.statusCode shouldBe 0
		result.stdout.trim() shouldBe "✅ Daily renewal job removed."
		result.stderr shouldBe ""
		verifyOrder {
			scheduler.status()
			scheduler.uninstall()
			scheduler.status()
		}
	}

	test("uninstall says that no job was installed, and still clears what a job systemd cannot read leaves") {
		every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

		val result = Omnisign().test(listOf("schedule", "uninstall"))

		result.statusCode shouldBe 0
		result.stdout.trim() shouldBe "⚪ Daily renewal job was not installed."
		result.stderr shouldBe ""
		verify(exactly = 1) { scheduler.uninstall() }
	}

	test("uninstall fails when the job is still installed afterwards, as the OS scheduler refused to remove it") {
		every { scheduler.status() } returns SchedulerStatus.INSTALLED

		val result = Omnisign().test(listOf("schedule", "uninstall"))

		result.statusCode shouldBe 1
		result.stdout shouldBe ""
		result.stderr.trim() shouldBe
			"❌ The daily renewal job could not be removed: the OS scheduler refused, and the job is still installed"
	}

	test("uninstall fails with the reason when the OS scheduler or a file of the job cannot be reached") {
		val timer = "/home/user/.config/systemd/user/omnisign-renewal.timer"
		val reasons = mapOf(
			IOException("Cannot run program \"schtasks\": error=2, No such file or directory") to
				"Cannot run program \"schtasks\": error=2, No such file or directory",
			AccessDeniedException(timer) to "$timer: Permission denied",
			IllegalStateException("systemd still runs its timer") to "systemd still runs its timer",
		)
		every { scheduler.status() } returns SchedulerStatus.INSTALLED
		for ((error, reason) in reasons) {
			every { scheduler.uninstall() } throws error

			val result = Omnisign().test(listOf("schedule", "uninstall"))

			result.statusCode shouldBe 1
			result.stdout shouldBe ""
			result.stderr.trim() shouldBe "❌ The daily renewal job could not be removed: $reason"
		}
	}

	test("uninstall fails with the reason when it cannot find out whether the job is installed") {
		every { scheduler.status() } throws IOException("Cannot run program \"schtasks\"")

		val result = Omnisign().test(listOf("schedule", "uninstall"))

		result.statusCode shouldBe 1
		result.stdout shouldBe ""
		result.stderr.trim() shouldBe
			"❌ The daily renewal job could not be removed: Cannot run program \"schtasks\""
	}
})
