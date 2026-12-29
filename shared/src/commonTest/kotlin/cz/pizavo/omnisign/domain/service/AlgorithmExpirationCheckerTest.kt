package cz.pizavo.omnisign.domain.service

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * Verifies [AlgorithmExpirationChecker] behaviour including DSS `UpdateDate` semantics.
 *
 * `UpdateDate` is the date the cryptographic suites in the validation policy were **last updated**.
 * - Algorithms whose expiry date is **after** `UpdateDate` → use lenient [AlgorithmConstraintsConfig.expirationLevelAfterUpdate].
 * - Algorithms whose expiry date is **before or on** `UpdateDate` → use strict [AlgorithmConstraintsConfig.expirationLevel].
 *
 * An override names a hash algorithm by its constant or by the name the validation policy gives it.
 */
class AlgorithmExpirationCheckerTest : FunSpec({
	
	val checker = AlgorithmExpirationChecker()
	
	val defaultConfig = AlgorithmConstraintsConfig(
		expirationLevel = AlgorithmConstraintLevel.FAIL,
		expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN
	)
	
	val allWarnConfig = AlgorithmConstraintsConfig(
		expirationLevel = AlgorithmConstraintLevel.WARN,
		expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN
	)
	
	val nullConfig = AlgorithmConstraintsConfig()
	
	val today = LocalDate(2026, 3, 1)

	val dayAfterDefaultUpdate = AlgorithmExpirationChecker.DEFAULT_UPDATE_DATE + DatePeriod(days = 1)

	test("non-expiring algorithms are always VALID") {
		listOf(
			HashAlgorithm.SHA256, HashAlgorithm.SHA384, HashAlgorithm.SHA512,
			HashAlgorithm.SHA3_256, HashAlgorithm.SHA3_384, HashAlgorithm.SHA3_512
		).forEach { alg ->
			checker.check(alg, defaultConfig, today) shouldBe AlgorithmStatus.VALID
		}
	}
	
	test("algorithm has expired on its expiration date already") {
		checker.check(
			HashAlgorithm.RIPEMD160, defaultConfig, LocalDate(2014, 8, 1)
		) shouldBe AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("algorithm is VALID the day before expiry") {
		checker.check(
			HashAlgorithm.RIPEMD160, defaultConfig, LocalDate(2014, 7, 31)
		) shouldBe AlgorithmStatus.VALID
	}
	
	test("RIPEMD160 expired before updateDate uses expirationLevel FAIL") {
		checker.check(HashAlgorithm.RIPEMD160, defaultConfig, today) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("null config falls back to DEFAULT and produces EXPIRED_FAIL for RIPEMD160") {
		checker.check(HashAlgorithm.RIPEMD160, nullConfig, today) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("DEFAULT config produces EXPIRED_FAIL for RIPEMD160") {
		checker.check(
			HashAlgorithm.RIPEMD160, AlgorithmConstraintsConfig.DEFAULT, today
		) shouldBe AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("WHIRLPOOL expired before updateDate uses expirationLevel FAIL") {
		checker.check(HashAlgorithm.WHIRLPOOL, defaultConfig, today) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("RIPEMD160 expired before updateDate uses expirationLevel WARN when set to WARN") {
		checker.check(HashAlgorithm.RIPEMD160, allWarnConfig, today) shouldBe
			AlgorithmStatus.EXPIRED_WARN
	}
	
	test("a level below WARN has the algorithm expire in silence, before and after updateDate") {
		listOf(AlgorithmConstraintLevel.INFORM, AlgorithmConstraintLevel.IGNORE).forEach { level ->
			withClue(level) {
				val before = AlgorithmConstraintsConfig(expirationLevel = level)
				checker.check(HashAlgorithm.RIPEMD160, before, today) shouldBe AlgorithmStatus.EXPIRED_SILENT

				val after = AlgorithmConstraintsConfig(
					expirationLevelAfterUpdate = level,
					expirationDateOverrides = mapOf("RIPEMD160" to dayAfterDefaultUpdate.toString()),
				)
				checker.check(HashAlgorithm.RIPEMD160, after, dayAfterDefaultUpdate) shouldBe
					AlgorithmStatus.EXPIRED_SILENT
			}
		}
	}

	test("a level the configuration leaves unset is the default policy's, whatever the other one is") {
		val silentAfter = AlgorithmConstraintsConfig(expirationLevelAfterUpdate = AlgorithmConstraintLevel.IGNORE)
		checker.check(HashAlgorithm.RIPEMD160, silentAfter, today) shouldBe AlgorithmStatus.EXPIRED_FAIL

		val silentBefore = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.IGNORE,
			expirationDateOverrides = mapOf("RIPEMD160" to dayAfterDefaultUpdate.toString()),
		)
		checker.check(HashAlgorithm.RIPEMD160, silentBefore, dayAfterDefaultUpdate) shouldBe
			AlgorithmStatus.EXPIRED_WARN
	}
	
	test("algorithm expired after updateDate uses expirationLevelAfterUpdate WARN") {
		val config = defaultConfig.copy(
			expirationDateOverrides = mapOf("RIPEMD160" to dayAfterDefaultUpdate.toString())
		)
		checker.check(HashAlgorithm.RIPEMD160, config, dayAfterDefaultUpdate + DatePeriod(days = 1)) shouldBe
			AlgorithmStatus.EXPIRED_WARN
	}

	test("algorithm expired after updateDate uses expirationLevelAfterUpdate FAIL when set") {
		val config = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
			expirationDateOverrides = mapOf("RIPEMD160" to dayAfterDefaultUpdate.toString())
		)
		checker.check(HashAlgorithm.RIPEMD160, config, dayAfterDefaultUpdate + DatePeriod(days = 1)) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("algorithm expired on exactly updateDate uses expirationLevel not AfterUpdate") {
		val updateDate = "2025-06-01"
		val config = defaultConfig.copy(
			policyUpdateDate = updateDate,
			expirationDateOverrides = mapOf("RIPEMD160" to updateDate)
		)
		checker.check(HashAlgorithm.RIPEMD160, config, today) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("custom constraintUpdateDate shifts which level is used") {
		val config = defaultConfig.copy(policyUpdateDate = "2010-01-01")
		checker.check(HashAlgorithm.RIPEMD160, config, today) shouldBe
			AlgorithmStatus.EXPIRED_WARN
	}
	
	test("override date in future makes bundled-expired algorithm VALID") {
		val config = defaultConfig.copy(expirationDateOverrides = mapOf("RIPEMD160" to "2050-01-01"))
		checker.check(HashAlgorithm.RIPEMD160, config, today) shouldBe AlgorithmStatus.VALID
	}
	
	test("override date on today has expired the algorithm, and one on tomorrow has not yet") {
		val due = dayAfterDefaultUpdate
		val dueToday = defaultConfig.copy(expirationDateOverrides = mapOf("RIPEMD160" to due.toString()))
		checker.check(HashAlgorithm.RIPEMD160, dueToday, due) shouldBe AlgorithmStatus.EXPIRED_WARN
		val dueTomorrow = defaultConfig.copy(
			expirationDateOverrides = mapOf("RIPEMD160" to (due + DatePeriod(days = 1)).toString())
		)
		checker.check(HashAlgorithm.RIPEMD160, dueTomorrow, due) shouldBe AlgorithmStatus.VALID
	}
	
	test("an override, ahead or passed, leaves the judgement of every other algorithm as it is") {
		val passed = dayAfterDefaultUpdate.toString()
		val base = defaultConfig.copy(expirationDateOverrides = mapOf("WHIRLPOOL" to passed))
		val later = dayAfterDefaultUpdate + DatePeriod(days = 30)
		checker.check(HashAlgorithm.WHIRLPOOL, base, later) shouldBe AlgorithmStatus.EXPIRED_WARN

		for (date in listOf(later.toString(), "2050-01-01")) {
			val own = base.copy(expirationDateOverrides = base.expirationDateOverrides + ("SHA384" to date))
			HashAlgorithm.entries.filterNot { it == HashAlgorithm.SHA384 }.forEach { algorithm ->
				withClue("$algorithm beside an override for $date") {
					checker.check(algorithm, own, later) shouldBe checker.check(algorithm, base, later)
				}
			}
		}
	}

	test("override date in past before updateDate yields EXPIRED_FAIL") {
		val config = defaultConfig.copy(expirationDateOverrides = mapOf("RIPEMD160" to "2010-01-01"))
		checker.check(HashAlgorithm.RIPEMD160, config, today) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("override on non-expiring algorithm with past date before updateDate yields EXPIRED_FAIL") {
		val config = defaultConfig.copy(expirationDateOverrides = mapOf("SHA256" to "2020-01-01"))
		checker.check(HashAlgorithm.SHA256, config, today) shouldBe
			AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("override on non-expiring algorithm with future date keeps VALID") {
		val config = defaultConfig.copy(expirationDateOverrides = mapOf("SHA256" to "2040-01-01"))
		checker.check(HashAlgorithm.SHA256, config, today) shouldBe AlgorithmStatus.VALID
	}
	
	test("effectiveExpirationDate returns override when present") {
		val config = defaultConfig.copy(expirationDateOverrides = mapOf("RIPEMD160" to "2040-06-15"))
		checker.effectiveExpirationDate(HashAlgorithm.RIPEMD160, config) shouldBe
			LocalDate(2040, 6, 15)
	}
	
	test("an override names a SHA-3 algorithm by its constant or by the validation policy's name alike") {
		for (key in listOf("SHA3_256", "SHA3-256")) {
			withClue(key) {
				val config = defaultConfig.copy(expirationDateOverrides = mapOf(key to "2020-01-01"))
				checker.effectiveExpirationDate(HashAlgorithm.SHA3_256, config) shouldBe LocalDate(2020, 1, 1)
				checker.check(HashAlgorithm.SHA3_256, config, today) shouldBe AlgorithmStatus.EXPIRED_FAIL
			}
		}
	}

	test("effectiveExpirationDate falls back to bundled date when no override") {
		checker.effectiveExpirationDate(HashAlgorithm.RIPEMD160, defaultConfig) shouldBe
			HashAlgorithm.RIPEMD160.expirationDate
	}
	
	test("effectiveExpirationDate returns null for non-expiring algo with no override") {
		checker.effectiveExpirationDate(HashAlgorithm.SHA256, defaultConfig).shouldBeNull()
	}

	test("an override whose date is not in the form YYYY-MM-DD counts as no override") {
		for (date in listOf("2050", "01.01.2050", "2050-02-30", "+12050-01-01", " 2050-01-01")) {
			val config = defaultConfig.copy(expirationDateOverrides = mapOf("RIPEMD160" to date))
			checker.effectiveExpirationDate(HashAlgorithm.RIPEMD160, config) shouldBe
				HashAlgorithm.RIPEMD160.expirationDate
			checker.check(HashAlgorithm.RIPEMD160, config, today) shouldBe AlgorithmStatus.EXPIRED_FAIL
		}
	}

	test("an update date that is not in the form YYYY-MM-DD gives way to the default update date") {
		val config = defaultConfig.copy(policyUpdateDate = "01.01.2010")
		checker.check(HashAlgorithm.RIPEMD160, config, today) shouldBe AlgorithmStatus.EXPIRED_FAIL
	}
	
	test("all non-expiring algorithms have no bundled expirationDate") {
		listOf(
			HashAlgorithm.SHA256, HashAlgorithm.SHA384, HashAlgorithm.SHA512,
			HashAlgorithm.SHA3_256, HashAlgorithm.SHA3_384, HashAlgorithm.SHA3_512
		).forEach { alg -> alg.expirationDate.shouldBeNull() }
	}
	
	test("expiring algorithms have non-null bundled expirationDate") {
		HashAlgorithm.RIPEMD160.expirationDate.shouldNotBeNull()
		HashAlgorithm.WHIRLPOOL.expirationDate.shouldNotBeNull()
	}
	
	test("warningMessage is a message by key, with the algorithm and its bundled expiration date") {
		checker.warningMessage(HashAlgorithm.RIPEMD160, defaultConfig) shouldBe
			LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01")
	}

	test("warningMessage uses override date when present") {
		val config = defaultConfig.copy(expirationDateOverrides = mapOf("RIPEMD160" to "2040-01-01"))
		checker.warningMessage(HashAlgorithm.RIPEMD160, config) shouldBe
			LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "RIPEMD160", "2040-01-01")
	}
})
