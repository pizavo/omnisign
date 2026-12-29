package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.FAIL
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.IGNORE
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.INFORM
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.WARN
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType.CUSTOM_FILE
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType.DEFAULT_ETSI
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.ALL_ACCEPTED
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.ALL_REJECTED
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.EXPIRED_BEFORE_POLICY_ACCEPTED
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.EXPIRED_BEFORE_POLICY_REJECTED
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_NOT_WARNED
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_REJECTED
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_WARNED
import cz.pizavo.omnisign.ui.model.PolicyDifference.OwnDate
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate

/**
 * Verifies what [differencesFromPolicy] finds stored settings to change about the validation policy: the algorithms
 * they date themselves, and what their two levels do with expired algorithms, compared with the default policy, whose
 * levels are known, and with a custom policy file, whose levels are not.
 */
class PolicyDifferenceTest : FunSpec({

	val today = LocalDate(2026, 12, 29)

	/** What the dates [overrides] change about the default policy, as of [today]. */
	fun datesOf(vararg overrides: Pair<String, String>): List<PolicyDifference> =
		AlgorithmConstraintsConfig(expirationDateOverrides = mapOf(*overrides))
			.differencesFromPolicy(DEFAULT_ETSI, today)

	/** What the levels [before] and [since] change about the policy of [policyType]. */
	fun levelsOf(
		policyType: ValidationPolicyType,
		before: AlgorithmConstraintLevel?,
		since: AlgorithmConstraintLevel?,
	): List<PolicyDifference> =
		AlgorithmConstraintsConfig(before, since).differencesFromPolicy(policyType, today)

	test("settings that store nothing change nothing, whichever policy applies") {
		for (policyType in ValidationPolicyType.entries) {
			AlgorithmConstraintsConfig().differencesFromPolicy(policyType).shouldBeEmpty()
		}
	}

	test("each date of its own is named with its algorithm, its key size and whether it has passed") {
		datesOf("RSA:1900" to "2030-12-31", "SHA3_256" to "2026-12-30", "DSA:1900" to "2026-12-28") shouldBe listOf(
			OwnDate("RSA", 1900, LocalDate(2030, 12, 31), passed = false),
			OwnDate("SHA3-256", null, LocalDate(2026, 12, 30), passed = false),
			OwnDate("DSA", 1900, LocalDate(2026, 12, 28), passed = true),
		)
	}

	test("an algorithm has expired for the whole of its own date") {
		datesOf("RIPEMD160" to today.toString()) shouldBe listOf(OwnDate("RIPEMD160", null, today, passed = true))
	}

	test("the dates count as of the current day when none is given") {
		val constraints = AlgorithmConstraintsConfig(
			expirationDateOverrides = mapOf("RIPEMD160" to "2020-01-01", "WHIRLPOOL" to "2999-12-31"),
		)

		constraints.differencesFromPolicy(DEFAULT_ETSI) shouldBe listOf(
			OwnDate("RIPEMD160", null, LocalDate(2020, 1, 1), passed = true),
			OwnDate("WHIRLPOOL", null, LocalDate(2999, 12, 31), passed = false),
		)
	}

	test("a date or a key size the validation policy passes over changes nothing") {
		datesOf(
			"RIPEMD160" to "31.12.2030",
			"RSA:big" to "2030-12-31",
			"RSA:" to "2030-12-31",
			"RSA:0" to "2030-12-31",
			"RSA:-1" to "2030-12-31",
		).shouldBeEmpty()
	}

	test("the smallest key size counts") {
		datesOf("RSA:1" to "2030-12-31") shouldBe listOf(OwnDate("RSA", 1, LocalDate(2030, 12, 31), passed = false))
	}

	test("only a date without a key size for an algorithm the policy dates by key size can but shorten it") {
		val shortened = listOf(
			"RSA", "RSASSA-PSS", "RSASSA_PSS", "DSA", "ECDSA", "EC", "ECC", "PLAIN-ECDSA", "PLAIN_ECDSA",
		)
		for (name in shortened) {
			withClue(name) {
				OwnDate(name, null, today, passed = false).onlyShortens shouldBe true
				OwnDate(name, 1900, today, passed = false).onlyShortens shouldBe false
			}
		}
		for (name in listOf("SHA1", "MD5", "RIPEMD160", "SHA3-256")) {
			withClue(name) { OwnDate(name, null, today, passed = false).onlyShortens shouldBe false }
		}
	}

	/** Check what each pair of levels in [expected] changes about the policy of [policyType]. */
	fun checkLevels(
		policyType: ValidationPolicyType,
		expected: Map<Pair<AlgorithmConstraintLevel?, AlgorithmConstraintLevel?>, List<ExpiredAlgorithms>>,
	) {
		for ((levels, differences) in expected) {
			withClue("$levels with $policyType") {
				levelsOf(policyType, levels.first, levels.second) shouldBe differences
			}
		}
	}

	test("a level counts where it differs from the default policy's, which rejects and then warns") {
		checkLevels(
			DEFAULT_ETSI,
			mapOf(
				(FAIL to WARN) to emptyList(),
				(FAIL to null) to emptyList(),
				(null to WARN) to emptyList(),
				(null to FAIL) to listOf(ALL_REJECTED),
				(FAIL to FAIL) to listOf(ALL_REJECTED),
				(null to INFORM) to listOf(EXPIRED_SINCE_POLICY_NOT_WARNED),
				(FAIL to IGNORE) to listOf(EXPIRED_SINCE_POLICY_NOT_WARNED),
				(WARN to null) to listOf(ALL_ACCEPTED),
				(WARN to WARN) to listOf(ALL_ACCEPTED),
				(INFORM to WARN) to listOf(ALL_ACCEPTED),
				(IGNORE to INFORM) to listOf(ALL_ACCEPTED),
				(WARN to FAIL) to listOf(EXPIRED_BEFORE_POLICY_ACCEPTED, EXPIRED_SINCE_POLICY_REJECTED),
			),
		)
	}

	test("every stored level counts with a custom policy file, and one that is not stored is not known") {
		checkLevels(
			CUSTOM_FILE,
			mapOf(
				(FAIL to WARN) to listOf(EXPIRED_BEFORE_POLICY_REJECTED, EXPIRED_SINCE_POLICY_WARNED),
				(FAIL to INFORM) to listOf(EXPIRED_BEFORE_POLICY_REJECTED, EXPIRED_SINCE_POLICY_NOT_WARNED),
				(FAIL to null) to listOf(EXPIRED_BEFORE_POLICY_REJECTED),
				(FAIL to FAIL) to listOf(ALL_REJECTED),
				(null to FAIL) to listOf(EXPIRED_SINCE_POLICY_REJECTED),
				(null to WARN) to listOf(EXPIRED_SINCE_POLICY_WARNED),
				(null to IGNORE) to listOf(EXPIRED_SINCE_POLICY_NOT_WARNED),
				(WARN to null) to listOf(EXPIRED_BEFORE_POLICY_ACCEPTED),
				(WARN to WARN) to listOf(ALL_ACCEPTED),
				(WARN to FAIL) to listOf(EXPIRED_BEFORE_POLICY_ACCEPTED, EXPIRED_SINCE_POLICY_REJECTED),
			),
		)
	}

	test("the dates come before what the levels do") {
		AlgorithmConstraintsConfig(
			expirationLevel = WARN,
			expirationDateOverrides = mapOf("RIPEMD160" to "2030-12-31"),
		).differencesFromPolicy(DEFAULT_ETSI, today) shouldBe
			listOf(OwnDate("RIPEMD160", null, LocalDate(2030, 12, 31), passed = false), ALL_ACCEPTED)
	}
})
