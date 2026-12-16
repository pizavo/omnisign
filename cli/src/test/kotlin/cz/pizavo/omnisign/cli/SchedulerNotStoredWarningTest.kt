package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Tests of [schedulerNotStoredWarning]: that the warning gives the reason the job's program, run time and log file
 * could not be saved in the configuration, with the error's details when it has any, says that the desktop app may
 * register the job again for itself, and asks for `schedule install` to be run again once the configuration can be
 * saved.
 */
class SchedulerNotStoredWarningTest : FunSpec({

	val advice = listOf(
		"   Until they are saved, the desktop app may register the job again for itself the next",
		"   time it starts. Run 'omnisign schedule install' again, with the same options, once",
		"   the configuration can be saved.",
	)

	test("gives the reason, what follows from it and what to do about it") {
		val error = ConfigurationError.readOnly("/home/me/.config/omnisign/config.json")

		schedulerNotStoredWarning(error).lines() shouldBe listOf(
			"⚠️  The job is installed, but its program, run time and log file could not be saved in the " +
				"configuration: The configuration file /home/me/.config/omnisign/config.json is read-only, so the " +
				"change was not saved.",
		) + advice
	}

	test("gives the error's details between its message and what follows from it") {
		val error = ConfigurationError.unreadable("/home/me/.config/omnisign/config.json", "Unexpected end of input")

		schedulerNotStoredWarning(error).lines() shouldBe listOf(
			"⚠️  The job is installed, but its program, run time and log file could not be saved in the " +
				"configuration: The configuration file /home/me/.config/omnisign/config.json cannot be read. " +
				"Fix the file, or move it elsewhere to start over from the defaults.",
			"   Details: Unexpected end of input",
		) + advice
	}
})
