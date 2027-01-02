package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.ades.policy.SigningKeyExpirationChecker
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.AlgorithmStatus
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Clock

/**
 * Verifies that the policy update date an earlier version stored in the configuration file has no effect any more:
 * [FileConfigRepository] reads the file without it and the next save writes none, so an algorithm that expired
 * between the validation policy's own update date and the stored one gives a warning, in validation and before
 * signing, where it was refused.
 */
class StoredPolicyUpdateDateTest : FunSpec({

	val policyDate = AlgorithmExpirationChecker.DEFAULT_UPDATE_DATE
	val expiry = policyDate + DatePeriod(days = 10)
	val storedDate = policyDate + DatePeriod(days = 40)
	val today = policyDate + DatePeriod(days = 60)

	/** Algorithm settings with [updateDate] in which RIPEMD160 and RSA from 1900 bits expire on [expiry]. */
	fun constraints(updateDate: LocalDate?) = AlgorithmConstraintsConfig(
		policyUpdateDate = updateDate?.toString(),
		expirationDateOverrides = mapOf("RIPEMD160" to expiry.toString(), "RSA:1900" to expiry.toString()),
	)

	/** A configuration whose global settings and profile `strict` both hold [constraints] with [updateDate]. */
	fun configuration(updateDate: LocalDate?): AppConfig {
		val validation = ValidationConfig(algorithmConstraints = constraints(updateDate))
		return AppConfig(
			global = GlobalConfig(validation = validation),
			profiles = mapOf("strict" to ProfileConfig(name = "strict", validation = validation)),
		)
	}

	/** The configuration file of a new folder called [name], as an earlier version wrote it on [storedDate]. */
	fun fileOfEarlierVersion(name: String): Path {
		val path = tempdir().toPath().resolve(name).createDirectories().resolve("config.json")
		path.writeText(Json.encodeToString(AppConfig.serializer(), configuration(storedDate)))
		path.readText() shouldContain storedDate.toString()
		return path
	}

	/** Whether a hash algorithm and a key that expired on [expiry] are refused today under [settings]. */
	fun refused(settings: AlgorithmConstraintsConfig): Pair<Boolean, Boolean> {
		val hash = AlgorithmExpirationChecker().check(HashAlgorithm.RIPEMD160, settings, today)
		val clock = mockk<Clock> { every { now() } returns today.atStartOfDayIn(TimeZone.UTC) }
		val key = SigningKeyExpirationChecker(clock = clock).expiredKey(EncryptionAlgorithm.RSA, 2048, settings)
			.shouldNotBeNull()
		key.date shouldBe expiry
		return (hash == AlgorithmStatus.EXPIRED_FAIL) to key.refused
	}

	/** The update date the validation policy names under [settings], by which DSS judges an expired algorithm. */
	fun updateDateInValidation(settings: AlgorithmConstraintsConfig) =
		AdESPolicy().cryptographicSuite(settings).shouldNotBeNull().cryptographicSuiteUpdateDate.shouldNotBeNull()

	test("an algorithm that expired between the policy's date and the stored one gives a warning again") {
		val stored = FileConfigRepository(fileOfEarlierVersion("judged")).loadConfig().shouldBeRight()
		val ofThePolicy = updateDateInValidation(AlgorithmConstraintsConfig())

		for (profile in listOf(null, stored.profiles.getValue("strict"))) {
			withClue("profile ${profile?.name}") {
				val resolved = ResolvedConfig.resolve(stored.global, profile, operationOverrides = null)
					.shouldBeRight().validation.algorithmConstraints

				refused(resolved) shouldBe (false to false)
				updateDateInValidation(resolved) shouldBe ofThePolicy
			}
		}
		refused(constraints(storedDate)) shouldBe (true to true)
		updateDateInValidation(constraints(storedDate)) shouldNotBe ofThePolicy
	}

	test("the file is read without the date, whichever way, and the next save writes none") {
		val path = fileOfEarlierVersion("saved")
		val repository = FileConfigRepository(path)

		repository.getCurrentConfig() shouldBe configuration(null)
		val loaded = repository.loadConfig().shouldBeRight()
		loaded shouldBe configuration(null)
		repository.changeConfig { it.right() }.shouldBeRight() shouldBe loaded

		path.readText() shouldNotContain storedDate.toString()
		FileConfigRepository(path).loadConfig().shouldBeRight() shouldBe configuration(null)
	}

	test("choosing the active profile writes the file without the date as well") {
		val path = fileOfEarlierVersion("active")

		FileConfigRepository(path).setActiveProfile("strict").shouldBeRight()

		path.readText() shouldNotContain storedDate.toString()
		FileConfigRepository(path).loadConfig().shouldBeRight() shouldBe
			configuration(null).copy(activeProfile = "strict")
	}
})
