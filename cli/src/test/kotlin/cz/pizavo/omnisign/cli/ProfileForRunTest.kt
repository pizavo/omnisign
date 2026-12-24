package cz.pizavo.omnisign.cli

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.io.path.writeText

/**
 * Tests of [profileForRun]: which profile a run of `sign`, `validate` or `timestamp` uses, and that
 * a profile the configuration does not have is refused rather than passed over for the global
 * settings.
 */
class ProfileForRunTest : FunSpec({

	val global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA256)
	val university = ProfileConfig(name = "university", hashAlgorithm = HashAlgorithm.SHA512)
	val department = ProfileConfig(name = "department", hashAlgorithm = HashAlgorithm.SHA384)
	val profiles = mapOf(university.name to university, department.name to department)

	/** A repository whose stored configuration is [config], whichever way it is read. */
	fun storing(config: AppConfig): ConfigRepository = mockk {
		coEvery { getCurrentConfig() } returns config
		coEvery { loadConfig() } returns config.right()
	}

	/** A repository whose configuration file cannot be read, and whose stand-in is the defaults. */
	fun unreadable(error: ConfigurationError): ConfigRepository = mockk {
		coEvery { getCurrentConfig() } returns AppConfig()
		coEvery { loadConfig() } returns error.left()
	}

	test("a run without --profile or an active profile takes the global settings alone") {
		storing(AppConfig(global = global, profiles = profiles))
			.profileForRun(null).shouldBeRight() shouldBe (global to null)
	}

	test("a run without --profile takes the active profile") {
		storing(AppConfig(global = global, profiles = profiles, activeProfile = "university"))
			.profileForRun(null).shouldBeRight() shouldBe (global to university)
	}

	test("--profile wins over the active profile") {
		storing(AppConfig(global = global, profiles = profiles, activeProfile = "university"))
			.profileForRun("department").shouldBeRight() shouldBe (global to department)
	}

	test("--profile naming a profile the configuration does not have is refused, with no details") {
		val error = storing(AppConfig(global = global, profiles = profiles))
			.profileForRun("univeristy").shouldBeLeft()

		error shouldBe ConfigurationError.profileNotFound("univeristy")
		error.details.shouldBeNull()
	}

	test("an active profile the configuration does not have is refused, and the details say how to choose another") {
		val error = storing(AppConfig(global = global, profiles = profiles, activeProfile = "removed"))
			.profileForRun(null).shouldBeLeft()

		error.message shouldBe "Profile 'removed' does not exist"
		error.details.shouldNotBeNull() shouldContain "It is the active profile. Choose another with " +
				"'omnisign config profile use <name>', or none with 'omnisign config profile use none'."
	}

	test("--profile naming a profile the configuration has is taken, though the active profile no longer exists") {
		storing(AppConfig(global = global, profiles = profiles, activeProfile = "removed"))
			.profileForRun("university").shouldBeRight() shouldBe (global to university)
	}

	test("--profile reports a configuration file that cannot be read, rather than a profile it lacks") {
		val error = ConfigurationError.unreadable(path = "/home/user/.config/omnisign/config.json")

		unreadable(error).profileForRun("university").shouldBeLeft() shouldBe error
	}

	test("without --profile, a configuration file that cannot be read leaves the run on the defaults") {
		val repository = unreadable(ConfigurationError.unreadable(path = "/home/user/.config/omnisign/config.json"))

		repository.profileForRun(null).shouldBeRight() shouldBe (GlobalConfig() to null)
		coVerify(exactly = 0) { repository.loadConfig() }
	}

	test("an account that can keep no configuration file, as one without a home directory, runs on the defaults") {
		val home = tempdir().toPath().resolve("home")
		home.writeText("a file where the home directory should be")
		val file = home.resolve("config.json")

		FileConfigRepository(file).profileForRun(null).shouldBeRight() shouldBe (GlobalConfig() to null)
		FileConfigRepository(file).profileForRun("university").shouldBeLeft().localizableText() shouldBe
			LocalizableText.of(MessageKey.CONFIG_NOT_CREATED, file.toAbsolutePath().toString())
	}
})
