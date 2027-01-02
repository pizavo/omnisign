package cz.pizavo.omnisign.commands.schedule

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.changesBySaving
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.cli.withRelativeFile
import cz.pizavo.omnisign.data.service.OsSchedulerService
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.savingConfigRepository
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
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
import java.io.File

/**
 * Behavioral tests for what `schedule install` does once the job is registered: it stores the
 * program, run time and log file it registered in the configuration, saves nothing over a
 * configuration it cannot read, warns on stderr when the configuration cannot be read or saved,
 * saying that the desktop app may register the job again and to install it again once the
 * configuration can be saved, and warns when the job stops running while the user is logged out,
 * as a systemd user timer does where lingering is off, and says nothing more where it keeps
 * running. A job the user had switched off is switched on, which the command says. A time or path
 * that would make a job that fails is refused before anything is registered or stored; which are is in
 * [ScheduleInstallOptionsTest][cz.pizavo.omnisign.cli.ScheduleInstallOptionsTest].
 *
 * The OS scheduler and the configuration are mocks, so no test registers a job or writes a file.
 * The configuration's fallback read answers the defaults, as it does in a process that has read
 * nothing yet, so that a save built on it would show.
 */
class ScheduleInstallTest : FunSpec({

	val scheduler: OsSchedulerService = mockk()
	val configRepository = savingConfigRepository()
	val exe = tempfile("omnisign").apply { setExecutable(true) }.absolutePath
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
				single<ConfigRepository> { configRepository }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(scheduler, configRepository)
		configRepository.changesBySaving()
		every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED
		every { scheduler.install(any(), any(), any(), any(), any()) } just runs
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
			scheduler.install(exe, 2, 0, null, switchOn = true)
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

	test("install switches a job on that the user had switched off, and says so only then") {
		every { scheduler.needsLingering() } returns false
		for (status in SchedulerStatus.entries) {
			clearMocks(scheduler, answers = false)
			every { scheduler.status() } returns status

			val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

			result.statusCode shouldBe 0
			result.stdout shouldContain "Daily renewal job installed."
			result.stdout.contains("The job was switched off and is now switched on again.") shouldBe
				(status == SchedulerStatus.SWITCHED_OFF)
			verifyOrder {
				scheduler.status()
				scheduler.install(exe, 2, 0, null, switchOn = true)
			}
		}
	}

	test("install does not say that a job is switched on again when registering it fails") {
		every { scheduler.status() } returns SchedulerStatus.SWITCHED_OFF
		every { scheduler.install(any(), any(), any(), any(), any()) } throws IllegalStateException("Access is denied.")

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 1
		result.stdout shouldBe ""
		result.stderr shouldContain "Access is denied."
	}

	test("install registers the job where the OS scheduler cannot be asked about it first") {
		every { scheduler.needsLingering() } returns false
		every { scheduler.status() } throws IllegalStateException("no answer")

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 0
		result.stdout shouldNotContain "switched off"
		verify(exactly = 1) { scheduler.install(exe, 2, 0, null, switchOn = true) }
	}

	test("install asks nothing about lingering when it could not register the job") {
		every { scheduler.install(any(), any(), any(), any(), any()) } throws IllegalStateException("no systemd here")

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
		val log = tempdir().resolve("omnisign-renew.log").absolutePath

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
			scheduler.install(exe, 5, 30, log, switchOn = true)
			configRepository.saveConfig(any())
		}
	}

	test("install registers and stores a relative program and log file as absolute paths") {
		every { scheduler.needsLingering() } returns false
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		withRelativeFile("omnisign") { typed, stored ->
			File(stored).setExecutable(true)

			val result = Omnisign().test(
				listOf("schedule", "install", "--cli-path", typed, "--log-file", "$typed.log"),
			)

			result.statusCode shouldBe 0
			verify(exactly = 1) { scheduler.install(stored, 2, 0, "$stored.log", switchOn = true) }
			saved.captured.schedulerConfig.cliExecutablePath shouldBe stored
			saved.captured.schedulerConfig.logFilePath shouldBe "$stored.log"
		}
	}

	test("install refuses a time or path that would make a job that fails, and registers and stores nothing") {
		listOf(
			listOf("--cli-path", exe, "--hour", "24"),
			listOf("--cli-path", exe, "--minute", "60"),
			listOf("--cli-path", "$exe-missing"),
			listOf("--cli-path", exe, "--log-file", tempdir().absolutePath),
		).forEach { options ->
			val result = Omnisign().test(listOf("schedule", "install") + options)

			result.statusCode shouldBe 1
			result.stdout shouldNotContain "installed"
		}

		verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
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
		verify(exactly = 1) { scheduler.install(exe, 2, 0, null, switchOn = true) }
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
		verify(exactly = 1) { scheduler.install(exe, 2, 0, null, switchOn = true) }
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}

	test("install stores nothing in the configuration when it could not register the job") {
		every { scheduler.install(any(), any(), any(), any(), any()) } throws IllegalStateException("no systemd here")

		val result = Omnisign().test(listOf("schedule", "install", "--cli-path", exe))

		result.statusCode shouldBe 1
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}
})
