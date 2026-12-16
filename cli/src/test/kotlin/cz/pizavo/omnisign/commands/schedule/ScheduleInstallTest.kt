package cz.pizavo.omnisign.commands.schedule

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.koin.dsl.module

/**
 * Behavioral tests for what `schedule install` does once the job is registered: it stores the
 * program, run time and log file it registered in the configuration, saves nothing over a
 * configuration it cannot read, warns on stderr when the configuration cannot be read or saved,
 * saying that the desktop app may register the job again and to install it again once the
 * configuration can be saved, and warns when the job stops running while the user is logged out,
 * as a systemd user timer does where lingering is off, and says nothing more where it keeps
 * running.
 *
 * The OS scheduler and the configuration are mocks, so no test registers a job or writes a file.
 * The configuration's fallback read answers the defaults, as it does in a process that has read
 * nothing yet, so that a save built on it would show.
 */
class ScheduleInstallTest : FunSpec({

	val scheduler: OsSchedulerService = mockk()
	val configRepository: ConfigRepository = mockk()
	val exe = "/opt/omnisign/bin/omnisign"
	val current = AppConfig(
		renewalJobs = mapOf("contracts" to RenewalJob(name = "contracts", globs = listOf("/srv/contracts/*.pdf"))),
		schedulerConfig = SchedulerConfig(
			cliExecutablePath = "/opt/omnisign/bin/OmniSign",
			runAtHour = 2,
			runAtMinute = 0,
			logFilePath = "/var/log/omnisign-desktop.log",
			stalenessThresholdDays = 7,
		),
	)

	extension(
		KoinExtension(
			module {
				single { scheduler }
				single { configRepository }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(scheduler, configRepository)
		every { scheduler.install(any(), any(), any(), any()) } just runs
		coEvery { configRepository.loadConfig() } returns current.right()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()
		coEvery { configRepository.saveConfig(any()) } returns Unit.right()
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
		result.stderr shouldNotContain "configuration"
	}

	test("install asks nothing about lingering when it could not register the job") {
		every { scheduler.install(any(), any(), any(), any()) } throws IllegalStateException("no systemd here")

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 1
		result.stderr shouldContain "no systemd here"
		result.stderr shouldNotContain "logged in"
		verify(exactly = 0) { scheduler.needsLingering() }
	}

	test("install stores the program, run time and log file it registered in the configuration") {
		every { scheduler.needsLingering() } returns false
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		val log = "/var/log/omnisign-renew.log"

		val result = Omnisign().test(
			listOf("schedule", "install", "--cli-path", exe, "--hour", "5", "--minute", "30", "--log-file", log),
		)

		result.statusCode shouldBe 0
		saved.captured shouldBe current.copy(
			schedulerConfig = current.schedulerConfig.copy(
				cliExecutablePath = exe,
				runAtHour = 5,
				runAtMinute = 30,
				logFilePath = log,
			),
		)
		coVerifyOrder {
			scheduler.install(exe, 5, 30, log)
			configRepository.saveConfig(any())
		}
	}

	test("install keeps the job and warns on stderr when the configuration cannot be saved") {
		every { scheduler.needsLingering() } returns false
		coEvery { configRepository.saveConfig(any()) } returns
			ConfigurationError.readOnly("/home/me/.config/omnisign/config.json").left()

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 0
		result.stdout shouldContain "Daily renewal job installed."
		result.stderr shouldContain "could not be saved in the configuration"
		result.stderr shouldContain "/home/me/.config/omnisign/config.json is read-only"
		result.stderr shouldContain "the desktop app may register the job again for itself"
		result.stderr shouldContain "Run 'omnisign schedule install' again, with the same options"
		verify(exactly = 1) { scheduler.install(exe, 2, 0, null) }
	}

	test("install keeps the job, saves nothing and warns on stderr when the configuration cannot be read") {
		every { scheduler.needsLingering() } returns false
		coEvery { configRepository.loadConfig() } returns
			ConfigurationError.unreadable("/home/me/.config/omnisign/config.json").left()

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 0
		result.stdout shouldContain "Daily renewal job installed."
		result.stderr shouldContain "could not be saved in the configuration"
		result.stderr shouldContain "/home/me/.config/omnisign/config.json cannot be read"
		result.stderr shouldContain "the desktop app may register the job again for itself"
		result.stderr shouldContain "Run 'omnisign schedule install' again, with the same options"
		verify(exactly = 1) { scheduler.install(exe, 2, 0, null) }
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}

	test("install stores nothing in the configuration when it could not register the job") {
		every { scheduler.install(any(), any(), any(), any()) } throws IllegalStateException("no systemd here")

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 1
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}
})
