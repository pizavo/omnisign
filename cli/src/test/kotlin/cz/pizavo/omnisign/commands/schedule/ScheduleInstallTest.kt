package cz.pizavo.omnisign.commands.schedule

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.OsSchedulerService
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder
import org.koin.dsl.module

/**
 * Behavioral tests for what `schedule install` tells once the job is registered: a warning on
 * stderr when the job stops running while the user is logged out, as a systemd user timer does
 * where lingering is off, and nothing more where it keeps running.
 *
 * The OS scheduler is a mock, so no test registers a job.
 */
class ScheduleInstallTest : FunSpec({

	val scheduler: OsSchedulerService = mockk()
	val exe = "/opt/omnisign/bin/omnisign"

	extension(
		KoinExtension(
			module { single { scheduler } },
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(scheduler)
		every { scheduler.install(any(), any(), any(), any()) } just runs
	}

	test("install warns on stderr, once the job is registered, that it stops while the user is logged out") {
		every { scheduler.needsLingering() } returns true

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 0
		result.stdout shouldContain "Daily renewal job installed."
		result.stderr shouldContain "The job runs only while you are logged in"
		result.stderr shouldContain "loginctl enable-linger \$USER"
		verifyOrder {
			scheduler.install(exe, 2, 0, null)
			scheduler.needsLingering()
		}
	}

	test("install gives no warning where the job keeps running while the user is logged out") {
		every { scheduler.needsLingering() } returns false

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 0
		result.stderr shouldNotContain "logged in"
	}

	test("install asks nothing about lingering when it could not register the job") {
		every { scheduler.install(any(), any(), any(), any()) } throws IllegalStateException("no systemd here")

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 1
		result.stderr shouldContain "no systemd here"
		result.stderr shouldNotContain "logged in"
		verify(exactly = 0) { scheduler.needsLingering() }
	}
})
