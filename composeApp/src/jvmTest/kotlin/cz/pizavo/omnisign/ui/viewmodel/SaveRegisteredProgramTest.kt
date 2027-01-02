package cz.pizavo.omnisign.ui.viewmodel

import cz.pizavo.omnisign.InMemoryConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

/**
 * Verifies that [saveRegisteredProgram] saves the program the daily renewal job was registered for, unless another
 * program saved one meanwhile, and that the job is registered once more when what is stored is not what it was
 * registered with.
 */
class SaveRegisteredProgramTest : FunSpec({

	val before = SchedulerConfig(cliExecutablePath = "/old/OmniSign", runAtHour = 5, runAtMinute = 30)

	/** What is stored, and what was registered again, once `/new/OmniSign` is saved over [stored]. */
	suspend fun saving(stored: SchedulerConfig, registered: SchedulerConfig = before) =
		InMemoryConfigRepository(AppConfig(schedulerConfig = stored)).let { repository ->
			val again = mutableListOf<SchedulerConfig>()
			repository.saveRegisteredProgram("/new/OmniSign", registered) { again += it }.shouldBeRight()
			repository.stored.schedulerConfig to again
		}

	test("the program is saved in place of the one it was registered for, and nothing is registered again") {
		val none = before.copy(cliExecutablePath = null)
		for (registered in listOf(before, none, before.copy(stalenessThresholdDays = 3))) {
			withClue(registered) {
				val (stored, again) = saving(registered, registered)

				stored shouldBe registered.copy(cliExecutablePath = "/new/OmniSign")
				again.shouldBeEmpty()
			}
		}
	}

	test("settings of the scheduler that are none of the job's may have changed meanwhile") {
		val (stored, again) = saving(before.copy(stalenessNotificationEnabled = false))

		stored shouldBe before.copy(cliExecutablePath = "/new/OmniSign", stalenessNotificationEnabled = false)
		again.shouldBeEmpty()
	}

	test("a program saved meanwhile stays, and the job is registered for it") {
		val other = before.copy(cliExecutablePath = "/cli/omnisign")

		saving(other) shouldBe (other to listOf(other))
	}

	test("a program that is no longer stored is no other program") {
		for (gone in listOf(null, "", " ")) {
			val (stored, again) = saving(before.copy(cliExecutablePath = gone))

			stored shouldBe before.copy(cliExecutablePath = "/new/OmniSign")
			again.shouldBeEmpty()
		}
	}

	test("a run time or a log file saved meanwhile is what the job is registered with") {
		for (changed in listOf(
			before.copy(runAtHour = 6),
			before.copy(runAtMinute = 31),
			before.copy(logFilePath = "/var/log/r.log"),
		)) {
			val (stored, again) = saving(changed)

			stored shouldBe changed.copy(cliExecutablePath = "/new/OmniSign")
			again shouldContainExactly listOf(stored)
		}
	}

	test("nothing is registered again when the configuration cannot be saved") {
		val repository = InMemoryConfigRepository(AppConfig(schedulerConfig = before.copy(runAtHour = 6)))
		val failure = ConfigurationError.saveFailed("Access is denied")
		repository.saveFailure = failure
		val again = mutableListOf<SchedulerConfig>()

		repository.saveRegisteredProgram("/new/OmniSign", before) { again += it }.shouldBeLeft() shouldBe failure

		again.shouldBeEmpty()
	}
})
