package cz.pizavo.omnisign.domain.usecase

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.repository.changesBySaving
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.savingConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot

/**
 * Verifies [SetGlobalConfigUseCase] update application, persistence,
 * and self-disabling algorithm rejection, and that a check finds what would be refused without saving.
 */
class SetGlobalConfigUseCaseTest : FunSpec({

	val configRepository = savingConfigRepository()
	val useCase = SetGlobalConfigUseCase(configRepository)

	beforeTest {
		clearMocks(configRepository)
		configRepository.changesBySaving()
	}

	val baseConfig = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B
		)
	)

	test("invoke persists updated global config") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }.shouldBeRight()

		saved.captured.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
	}

	test("invoke preserves non-global parts of AppConfig") {
		val configWithProfile = baseConfig.copy(activeProfile = "p1")
		coEvery { configRepository.loadConfig() } returns configWithProfile.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase { copy(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T) }.shouldBeRight()

		saved.captured.activeProfile shouldBe "p1"
	}

	test("invoke rejects update that disables the default hash algorithm") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase {
			copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA256))
		}.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
			.message shouldContain "SHA256"

		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}

	test("invoke rejects update that disables the default encryption algorithm") {
		val configWithEnc = baseConfig.copy(
			global = baseConfig.global.copy(defaultEncryptionAlgorithm = EncryptionAlgorithm.RSA)
		)
		coEvery { configRepository.loadConfig() } returns configWithEnc.right()

		useCase {
			copy(disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.RSA))
		}.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
			.message shouldContain "RSA"
	}

	test("invoke rejects update that disables the hash algorithm the timestamp server is set to") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase {
			copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example/tsr"),
				disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
			)
		}.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
			.message shouldContain "SHA512"

		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}

	test("invoke allows disabling the default timestamp hash algorithm once the timestamp server is set to another") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase {
			copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example/tsr", hashAlgorithm = HashAlgorithm.SHA256),
				disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
			)
		}.shouldBeRight()

		saved.captured.global.timestampServer?.hashAlgorithm shouldBe HashAlgorithm.SHA256
	}

	test("invoke allows disabling non-default algorithms") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase {
			copy(disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.WHIRLPOOL))
		}.shouldBeRight()

		saved.captured.global.disabledHashAlgorithms shouldBe
			setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.WHIRLPOOL)
	}

	test("invoke allows disabling encryption algorithms when default is null") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase {
			copy(disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA))
		}.shouldBeRight()
	}

	test("invoke allows changing default hash to a non-disabled algorithm") {
		val config = baseConfig.copy(
			global = baseConfig.global.copy(disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160))
		)
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase { copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }.shouldBeRight()

		saved.captured.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("check returns what invoke would refuse an update for, and saves nothing") {
		val unreadable = ConfigurationError.unreadable("/cfg/config.json")
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		coEvery { configRepository.saveConfig(any()) } returns Unit.right()

		useCase.check { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }.shouldBeRight()
		useCase.check { copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA256)) }.shouldBeLeft() shouldBe
			ConfigurationError.cannotDisableDefaultHash(HashAlgorithm.SHA256.name)

		coEvery { configRepository.loadConfig() } returns unreadable.left()
		useCase.check { this }.shouldBeLeft() shouldBe unreadable

		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}

	test("changeAll saves the whole configuration once and answers with it") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		coEvery { configRepository.saveConfig(any()) } returns Unit.right()
		val changed = AppConfig(
			global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512),
			schedulerConfig = SchedulerConfig(runAtHour = 5),
		)

		useCase.changeAll { current ->
			current shouldBe baseConfig
			changed
		}.shouldBeRight() shouldBe changed

		coVerify(exactly = 1) { configRepository.saveConfig(changed) }
	}

	test("changeAll and checkAll refuse a configuration that disables its own default, and save nothing") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val refused = { current: AppConfig ->
			current.copy(global = current.global.copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA256)))
		}

		val refusal = ConfigurationError.cannotDisableDefaultHash(HashAlgorithm.SHA256.name)
		useCase.changeAll(refused).shouldBeLeft() shouldBe refusal
		useCase.checkAll(refused).shouldBeLeft() shouldBe refusal
		useCase.checkAll { it.copy(activeProfile = "p1") }.shouldBeRight()

		coVerify(exactly = 0) { configRepository.saveConfig(any()) }
	}
})


