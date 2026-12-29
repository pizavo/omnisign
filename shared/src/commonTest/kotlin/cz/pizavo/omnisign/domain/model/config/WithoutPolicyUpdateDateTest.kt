package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [withoutPolicyUpdateDates] and its counterparts for the global settings and for one profile
 * take the policy update date away and nothing else.
 */
class WithoutPolicyUpdateDateTest : FunSpec({

	/** Validation settings that set every part of the algorithm settings, with [updateDate] among them. */
	fun validation(updateDate: String?) = ValidationConfig(
		checkRevocation = false,
		algorithmConstraints = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
			policyUpdateDate = updateDate,
			expirationDateOverrides = mapOf("RSA:1900" to "2030-12-31"),
		),
	)

	/** Global settings with [updateDate] and another setting beside it. */
	fun global(updateDate: String?) =
		GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512, validation = validation(updateDate))

	/** A profile called [name] with [updateDate] and another setting beside it. */
	fun profile(name: String, updateDate: String?) =
		ProfileConfig(name = name, hashAlgorithm = HashAlgorithm.SHA384, validation = validation(updateDate))

	/** A configuration in which the global settings and two of three profiles hold [updateDate]. */
	fun configuration(updateDate: String?) = AppConfig(
		global = global(updateDate),
		profiles = mapOf(
			"first" to profile("first", updateDate),
			"second" to profile("second", updateDate),
			"plain" to ProfileConfig(name = "plain"),
		),
		activeProfile = "first",
	)

	test("a configuration loses the date of its global settings and of every profile, and keeps all the rest") {
		configuration("2026-11-12").withoutPolicyUpdateDates() shouldBe configuration(null)
	}

	test("the global settings and a profile on their own lose theirs, an unreadable one included") {
		global("12.11.2026").withoutPolicyUpdateDate() shouldBe global(null)
		profile("first", "12.11.2026").withoutPolicyUpdateDate() shouldBe profile("first", null)
	}

	test("a configuration without such a date stays as it is") {
		configuration(null).withoutPolicyUpdateDates() shouldBe configuration(null)
	}
})
