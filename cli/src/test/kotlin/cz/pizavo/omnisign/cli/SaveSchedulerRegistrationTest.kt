package cz.pizavo.omnisign.cli

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.savingConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.yield

/**
 * Tests of [saveSchedulerRegistration]: that it stores the program, run time and log file the daily renewal job
 * was registered with in the configuration as it is read now, keeping the rest of the configuration and the
 * scheduler's other settings, that it saves nothing over a configuration it cannot read, and that it returns the
 * error of a read or a save that failed.
 *
 * The configuration is a mock whose reads and saves suspend first, as reading and writing its file does, except
 * in the test of a configuration that answers at once.
 */
class SaveSchedulerRegistrationTest : FunSpec({

	val current = AppConfig(
		renewalJobs = mapOf("contracts" to RenewalJob(name = "contracts", globs = listOf("/srv/contracts/*.pdf"))),
		schedulerConfig = SchedulerConfig(
			cliExecutablePath = "/opt/omnisign/bin/OmniSign",
			runAtHour = 2,
			runAtMinute = 0,
			logFilePath = "/var/log/omnisign-desktop.log",
			stalenessNotificationEnabled = false,
			stalenessThresholdDays = 7,
		),
	)

	/**
	 * A repository holding [current], which both of its reads answer, whose saves capture what they are given in
	 * [saved] and answer [result]. Each read and save suspends first when [suspending] is `true`, and answers at
	 * once otherwise.
	 */
	fun savingInto(
		saved: CapturingSlot<AppConfig>,
		result: OperationResult<Unit> = Unit.right(),
		suspending: Boolean = true,
	): ConfigRepository = savingConfigRepository {
		coEvery { loadConfig() } coAnswers {
			if (suspending) yield()
			current.right()
		}
		coEvery { getCurrentConfig() } coAnswers {
			if (suspending) yield()
			current
		}
		coEvery { saveConfig(capture(saved)) } coAnswers {
			if (suspending) yield()
			result
		}
	}

	test("stores the program, run time and log file the job was registered with, and keeps the rest") {
		val saved = slot<AppConfig>()

		savingInto(saved)
			.saveSchedulerRegistration("/opt/omnisign-cli/bin/omnisign", 5, 30, "/var/log/omnisign-renew.log")
			.shouldBeRight()

		saved.captured shouldBe current.copy(
			schedulerConfig = current.schedulerConfig.copy(
				cliExecutablePath = "/opt/omnisign-cli/bin/omnisign",
				runAtHour = 5,
				runAtMinute = 30,
				logFilePath = "/var/log/omnisign-renew.log",
			),
		)
	}

	test("stores no log file for a job registered without one") {
		val saved = slot<AppConfig>()

		savingInto(saved).saveSchedulerRegistration("/opt/omnisign-cli/bin/omnisign", 2, 0, null).shouldBeRight()

		saved.captured.schedulerConfig.logFilePath.shouldBeNull()
	}

	test("stores the job's settings in a configuration that answers at once") {
		val saved = slot<AppConfig>()

		savingInto(saved, suspending = false)
			.saveSchedulerRegistration("/opt/omnisign-cli/bin/omnisign", 5, 30, null)
			.shouldBeRight()

		saved.captured.schedulerConfig shouldBe current.schedulerConfig.copy(
			cliExecutablePath = "/opt/omnisign-cli/bin/omnisign",
			runAtHour = 5,
			runAtMinute = 30,
			logFilePath = null,
		)
	}

	test("returns the error of a save that failed") {
		val failure = ConfigurationError.readOnly("/home/me/.config/omnisign/config.json")

		savingInto(slot(), failure.left())
			.saveSchedulerRegistration("/opt/omnisign-cli/bin/omnisign", 2, 0, null)
			.shouldBeLeft() shouldBe failure
	}

	test("saves nothing over a configuration it cannot read, and returns the read's error") {
		val failure = ConfigurationError.unreadable("/home/me/.config/omnisign/config.json")
		val repository = savingConfigRepository {
			coEvery { loadConfig() } coAnswers {
				yield()
				failure.left()
			}
			coEvery { getCurrentConfig() } returns AppConfig()
			coEvery { saveConfig(any()) } returns Unit.right()
		}

		repository.saveSchedulerRegistration("/opt/omnisign-cli/bin/omnisign", 2, 0, null)
			.shouldBeLeft() shouldBe failure

		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}
})
