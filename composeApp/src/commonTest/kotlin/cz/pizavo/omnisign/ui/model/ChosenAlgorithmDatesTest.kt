package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate

/**
 * Unit tests for the dates the user chooses for single algorithms in the settings dialog, as [GlobalConfigEditState]
 * holds them: what a save makes of them and of what is stored beside them, when they are a change to save, how they go
 * together with following the validation policy, and what is left of them after a save.
 */
class ChosenAlgorithmDatesTest : FunSpec({

	val policyDate = LocalDate(2028, 3, 1)
	val year2030 = LocalDate(2030, 1, 1)
	val year2031 = LocalDate(2031, 1, 1)
	val rsa = ExpiringAlgorithm("RSA", 1900, policyDate)
	val pss = ExpiringAlgorithm("RSASSA-PSS", 1900, policyDate)
	val sha = ExpiringAlgorithm("SHA224", null, policyDate)

	val stored = AlgorithmConstraintsConfig(
		expirationLevel = AlgorithmConstraintLevel.WARN,
		expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
		expirationDateOverrides = mapOf("MD5" to "2029-12-31", "RSASSA_PSS:1900" to "2029-06-30", "RSA:" to "soon"),
	)
	val loaded = GlobalConfigEditState(algorithmConstraints = stored)

	/** [stored] with [dates] in place of its own. */
	fun storedWith(vararg dates: Pair<String, String>): AlgorithmConstraintsConfig =
		stored.copy(expirationDateOverrides = dates.toMap())

	test("a chosen date is saved beside everything else that is stored, under the key that is there already") {
		loaded.pendingAlgorithmConstraints shouldBe stored
		loaded.withAlgorithmDate(rsa, year2030).withAlgorithmDate(pss, year2031).withAlgorithmDate(sha, year2030)
			.savedAlgorithmConstraints(stored) shouldBe storedWith(
			"MD5" to "2029-12-31",
			"RSASSA_PSS:1900" to "2031-01-01",
			"RSA:" to "soon",
			"RSA:1900" to "2030-01-01",
			"SHA224" to "2030-01-01",
		)
	}

	test("of two spellings of one algorithm that are stored, a chosen date leaves one") {
		loaded.withAlgorithmDate(pss, year2031).savedAlgorithmConstraints(
			storedWith("RSASSA-PSS:1900" to "2029-01-01", "RSASSA_PSS:1900" to "2029-06-30"),
		) shouldBe storedWith("RSASSA-PSS:1900" to "2031-01-01")
	}

	test("the policy's own date is not saved, but removes the one that is stored") {
		loaded.withAlgorithmDate(rsa, policyDate).pendingAlgorithmConstraints shouldBe stored
		loaded.withAlgorithmDate(pss, policyDate).pendingAlgorithmConstraints shouldBe
			storedWith("MD5" to "2029-12-31", "RSA:" to "soon")
	}

	test("a chosen date is a change to save, and choosing what is stored again undoes it") {
		loaded.withAlgorithmDate(rsa, year2030).contentEquals(loaded) shouldBe false
		loaded.withAlgorithmDate(rsa, year2030).withAlgorithmDate(rsa, policyDate).contentEquals(loaded) shouldBe true
		loaded.withAlgorithmDate(pss, year2031).contentEquals(loaded) shouldBe false
		loaded.withAlgorithmDate(pss, year2031).withAlgorithmDate(pss, LocalDate(2029, 6, 30))
			.contentEquals(loaded) shouldBe true
	}

	test("an algorithm that follows the policy again loses its date in whatever spelling, and nothing else changes") {
		for (dates in listOf(
			mapOf("RSASSA_PSS:1900" to policyDate.toString()),
			mapOf("RSASSA-PSS:1900" to "2029-06-30"),
			mapOf("RSASSA-PSS:1900" to "2029-01-01", "RSASSA_PSS:1900" to "2029-06-30"),
		)) {
			val others = mapOf("MD5" to "2029-12-31", "RSASSA_PSS:3000" to "2035-01-01", "RSA:" to "soon")
			val form = GlobalConfigEditState(
				algorithmConstraints = stored.copy(expirationDateOverrides = others + dates),
			)

			val following = form.followingValidationPolicyFor(pss)

			following.pendingAlgorithmConstraints shouldBe stored.copy(expirationDateOverrides = others)
			following.contentEquals(form) shouldBe false
			following.withAlgorithmDate(rsa, year2030).pendingAlgorithmConstraints shouldBe
				stored.copy(expirationDateOverrides = others + ("RSA:1900" to "2030-01-01"))
		}
	}

	test("an algorithm that follows the policy again has the date of whichever policy is chosen after that") {
		val form = loaded.withAlgorithmDate(sha, year2030).followingValidationPolicyFor(pss)
		val newer = LocalDate(2033, 4, 5)
		for (date in listOf(policyDate, newer)) {
			val row = form.pendingAlgorithmConstraints.dateRow(pss.copy(date = date))
			row.date shouldBe date
			row.hasOwnDate shouldBe false
		}
		form.pendingAlgorithmConstraints.dateRow(sha.copy(date = newer)).date shouldBe year2030
	}

	test("a date chosen for an algorithm that then follows the policy again is no change to save") {
		loaded.withAlgorithmDate(rsa, year2030).followingValidationPolicyFor(rsa).contentEquals(loaded) shouldBe true
		loaded.followingValidationPolicyFor(rsa).contentEquals(loaded) shouldBe true
	}

	test("following the validation policy drops the dates chosen so far, and a date chosen after that is saved") {
		val following = loaded.withAlgorithmDate(rsa, year2030).followingValidationPolicy()

		following.pendingAlgorithmConstraints shouldBe AlgorithmConstraintsConfig()
		following.contentEquals(loaded) shouldBe false
		following.withAlgorithmDate(pss, year2031).pendingAlgorithmConstraints shouldBe
			AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RSASSA-PSS:1900" to "2031-01-01"))
		GlobalConfigEditState().withAlgorithmDate(rsa, year2030).followingValidationPolicy()
			.contentEquals(GlobalConfigEditState()) shouldBe true
	}

	test("after a save the form holds what was saved, and nothing is left to save") {
		for (saved in listOf(
			loaded,
			loaded.withAlgorithmDate(rsa, year2030),
			loaded.withAlgorithmDate(pss, policyDate),
			loaded.followingValidationPolicy(),
			loaded.followingValidationPolicy().withAlgorithmDate(rsa, year2030),
		)) {
			saved.withAlgorithmConstraintsSavedAs(saved) shouldBe
				GlobalConfigEditState(algorithmConstraints = saved.pendingAlgorithmConstraints)
		}
	}

	test("a date chosen while a save runs is still to be saved, over what the save wrote") {
		val saved = loaded.withAlgorithmDate(rsa, year2030).withAlgorithmDate(sha, year2030)
		val changed = saved.withAlgorithmDate(rsa, year2031).withAlgorithmDate(pss, policyDate)

		val after = changed.withAlgorithmConstraintsSavedAs(saved)

		after.algorithmConstraints shouldBe saved.pendingAlgorithmConstraints
		after.chosenAlgorithmDates shouldBe mapOf(rsa.key to year2031, pss.key to null)
		after.pendingAlgorithmConstraints shouldBe
			storedWith("MD5" to "2029-12-31", "RSA:" to "soon", "RSA:1900" to "2031-01-01", "SHA224" to "2030-01-01")

		val undone = saved.withAlgorithmDate(rsa, policyDate).withAlgorithmConstraintsSavedAs(saved)
		undone.pendingAlgorithmConstraints.expirationDateOverrides.keys shouldBe
			setOf("MD5", "RSASSA_PSS:1900", "RSA:", "SHA224")
	}

	test("a request to follow the policy made while a save runs takes back the dates the save wrote") {
		for (saved in listOf(
			loaded.withAlgorithmDate(rsa, year2030),
			loaded.followingValidationPolicy().withAlgorithmDate(rsa, year2030),
		)) {
			val requested = saved.followingValidationPolicy()

			requested.withAlgorithmConstraintsSavedAs(saved).pendingAlgorithmConstraints shouldBe
				AlgorithmConstraintsConfig()
			requested.withAlgorithmDate(sha, year2030).withAlgorithmConstraintsSavedAs(saved)
				.pendingAlgorithmConstraints shouldBe
				AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("SHA224" to "2030-01-01"))
			requested.withAlgorithmDate(rsa, year2030).withAlgorithmConstraintsSavedAs(saved)
				.pendingAlgorithmConstraints shouldBe
				AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RSA:1900" to "2030-01-01"))
		}
	}

	test("a request to follow the policy that the save carried out is done, with dates chosen since still to save") {
		val saved = loaded.followingValidationPolicy()

		val after = saved.withAlgorithmDate(rsa, year2030).withAlgorithmConstraintsSavedAs(saved)

		after.followValidationPolicy shouldBe false
		after.algorithmConstraints shouldBe AlgorithmConstraintsConfig()
		after.chosenAlgorithmDates shouldBe mapOf(rsa.key to year2030)
	}
})
