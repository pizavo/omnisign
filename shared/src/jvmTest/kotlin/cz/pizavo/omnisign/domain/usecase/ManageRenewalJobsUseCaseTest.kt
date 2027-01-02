package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.repository.changesBySaving
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.savingConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot

/**
 * Verifies [ManageRenewalJobsUseCase] CRUD operations and error handling
 * using Arrow-specific Kotest matchers, and that upsert refuses, saving nothing, a job that no run could use as
 * meant: one with a blank name, a renewal buffer under a day, a negative number of backups, or a profile that does
 * not exist.
 */
class ManageRenewalJobsUseCaseTest : FunSpec({
	
	val configRepository = savingConfigRepository()
	val useCase = ManageRenewalJobsUseCase(configRepository)
	
	val baseConfig = AppConfig()
	
	beforeTest {
		clearMocks(configRepository)
		configRepository.changesBySaving()
	}
	
	fun job(name: String, globs: List<String> = listOf("/docs/**/*.pdf")) =
		RenewalJob(name = name, globs = globs)
	
	test("upsert saves a new job") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		
		useCase.upsert(job("j1")).shouldBeRight()
		
		saved.captured.renewalJobs.shouldHaveSize(1)
		saved.captured.renewalJobs["j1"]?.name shouldBe "j1"
	}
	
	test("upsert replaces an existing job") {
		val existing = baseConfig.copy(renewalJobs = mapOf("j1" to job("j1", listOf("/old/**"))))
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		
		useCase.upsert(job("j1", listOf("/new/**"))).shouldBeRight()

		saved.captured.renewalJobs["j1"]?.globs shouldBe listOf("/new/**")
	}

	test("upsert stores a job under its name without the whitespace around it") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsert(job("  j1\t")).shouldBeRight()

		saved.captured.renewalJobs.keys shouldBe setOf("j1")
		saved.captured.renewalJobs.getValue("j1").name shouldBe "j1"
	}

	test("upsert refuses a blank name, a buffer under a day and a negative number of backups, saving nothing") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.upsert(job(" ")).shouldBeLeft() shouldBe ConfigurationError.renewalJobNameBlank()
		useCase.upsert(job("j1").copy(renewalBufferDays = 0)).shouldBeLeft() shouldBe
			ConfigurationError.renewalJobBufferDaysInvalid("j1", 0)
		useCase.upsert(job(" j1 ").copy(renewalBufferDays = -30)).shouldBeLeft() shouldBe
			ConfigurationError.renewalJobBufferDaysInvalid("j1", -30)
		useCase.upsert(job("j1").copy(backupRetention = -1)).shouldBeLeft() shouldBe
			ConfigurationError.renewalJobBackupsInvalid("j1", -1)

		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}

	test("upsert takes a buffer of one day and no backups") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsert(job("j1").copy(renewalBufferDays = 1, backupRetention = 0)).shouldBeRight()

		saved.captured.renewalJobs.getValue("j1").renewalBufferDays shouldBe 1
		saved.captured.renewalJobs.getValue("j1").backupRetention shouldBe 0
	}

	test("upsert refuses a profile that does not exist, saving nothing, and takes one that does") {
		val config = baseConfig.copy(profiles = mapOf("corp" to ProfileConfig(name = "corp")))
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsert(job("j1").copy(profile = "corpp")).shouldBeLeft() shouldBe
			ConfigurationError.profileNotFound("corpp")
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }

		useCase.upsert(job("j1").copy(profile = "corp")).shouldBeRight()
		saved.captured.renewalJobs.getValue("j1").profile shouldBe "corp"
	}

	test("remove deletes existing job") {
		val existing = baseConfig.copy(renewalJobs = mapOf("j1" to job("j1")))
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		
		useCase.remove("j1").shouldBeRight()
		
		saved.captured.renewalJobs.shouldBeEmpty()
	}
	
	test("remove returns error for unknown job") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.remove("nonexistent").shouldBeLeft()
		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}
	
	test("get returns correct job") {
		val config = baseConfig.copy(renewalJobs = mapOf("j1" to job("j1")))
		coEvery { configRepository.loadConfig() } returns config.right()
		
		useCase.get("j1").shouldBeRight().name shouldBe "j1"
	}
	
	test("get returns error for unknown job") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.get("missing").shouldBeLeft()
	}
	
	test("list returns all jobs") {
		val config = baseConfig.copy(
			renewalJobs = mapOf("a" to job("a"), "b" to job("b"))
		)
		coEvery { configRepository.loadConfig() } returns config.right()
		
		val jobs = useCase.list().shouldBeRight()
		jobs.keys shouldBe setOf("a", "b")
	}
	
	test("list returns empty map when no jobs configured") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.list().shouldBeRight().shouldBeEmpty()
	}
})

