package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate

/**
 * Unit tests for [dateRow]: which date the settings dialog shows for an algorithm the validation policy lets expire,
 * which ones it offers, and which of them it asks about first.
 */
class AlgorithmDateRowTest : FunSpec({

	val today = LocalDate(2026, 6, 15)
	val policyDate = LocalDate(2028, 3, 1)
	val rsa = ExpiringAlgorithm("RSA", 1900, policyDate)
	val sha = ExpiringAlgorithm("SHA224", null, policyDate)

	/** 1 January of each of [years]. */
	fun newYears(years: IntRange): List<LocalDate> = years.map { LocalDate(it, 1, 1) }

	/** The settings that hold [dates], by the text of their key. */
	fun own(vararg dates: Pair<String, String>): AlgorithmConstraintsConfig =
		AlgorithmConstraintsConfig(expirationDateOverrides = dates.toMap())

	test("without a date of the user's own, the policy's applies, and the next ten years are offered after it") {
		for (algorithm in listOf(rsa, sha)) {
			own().dateRow(algorithm, today) shouldBe AlgorithmDateRow(
				algorithm = algorithm,
				date = policyDate,
				options = listOf(policyDate) + newYears(2029..2038),
				hasOwnDate = false,
				setByOtherDate = false,
			)
		}
	}

	test("once the policy's date has passed, only days still ahead are offered beside it") {
		own().dateRow(rsa, LocalDate(2031, 12, 31)).options shouldBe listOf(policyDate) + newYears(2032..2041)
		own().dateRow(rsa, LocalDate(2032, 1, 1)).options shouldBe listOf(policyDate) + newYears(2033..2042)
	}

	test("no later date is offered than the policy gives the next larger key") {
		own().dateRow(rsa.copy(latestDate = LocalDate(2031, 1, 1)), today).options shouldBe
			listOf(policyDate) + newYears(2029..2031)
		own().dateRow(rsa.copy(latestDate = LocalDate(2030, 12, 31)), today).options shouldBe
			listOf(policyDate) + newYears(2029..2030)
		own().dateRow(rsa.copy(latestDate = policyDate), today).options shouldBe listOf(policyDate)
	}

	test("a date of the user's own applies, and is offered in its place where it is none of the others") {
		val between = LocalDate(2030, 6, 30)
		own("RSA:1900" to "2030-06-30").dateRow(rsa, today) shouldBe AlgorithmDateRow(
			algorithm = rsa,
			date = between,
			options = listOf(policyDate) + newYears(2029..2030) + between + newYears(2031..2038),
			hasOwnDate = true,
			setByOtherDate = false,
		)
		own("RSA:1900" to "2030-01-01").dateRow(rsa, today).options shouldBe
			listOf(policyDate) + newYears(2029..2038)
		own("RSA:1900" to "2027-06-30").dateRow(rsa, today).options shouldBe
			listOf(policyDate, LocalDate(2027, 6, 30)) + newYears(2029..2038)
		own("SHA224" to "2060-01-01").dateRow(sha, today).options.last() shouldBe LocalDate(2060, 1, 1)
		own("RSASSA_PSS:1900" to "2030-06-30").dateRow(rsa.copy(algorithm = "RSASSA-PSS"), today).date shouldBe between
	}

	test("a date for this very entry is one of the user's own, also when it equals the policy's") {
		for (key in listOf("RSASSA-PSS:1900", "RSASSA_PSS:1900")) {
			val pinned = own(key to policyDate.toString()).dateRow(rsa.copy(algorithm = "RSASSA-PSS"), today)
			pinned.date shouldBe policyDate
			pinned.hasOwnDate shouldBe true
		}
		for (key in listOf("RSA", "RSA:1000", "RSA:3000", "RSASSA-PSS:1900", "RSA:")) {
			own(key to policyDate.toString()).dateRow(rsa, today).hasOwnDate shouldBe false
		}
	}

	test("a date the validation policy passes over counts for nothing here either") {
		own("RSA:1900" to "1 January 2030", "RSA:" to "2027-01-01", "RSA:0" to "2035-01-01", "MD5" to "2035-01-01")
			.dateRow(rsa, today) shouldBe own().dateRow(rsa, today)
	}

	test("a date for the name alone is the latest for every key size, and one before the policy's leaves no choice") {
		val early = own("RSA" to "2027-01-01", "RSA:1900" to "2035-01-01").dateRow(rsa, today)
		early.date shouldBe LocalDate(2027, 1, 1)
		early.setByOtherDate shouldBe true

		val late = own("RSA" to "2030-06-30").dateRow(rsa, today)
		late.date shouldBe policyDate
		late.options shouldBe listOf(policyDate) + newYears(2029..2030)
		late.setByOtherDate shouldBe false

		own("RSA" to policyDate.toString()).dateRow(rsa, today).setByOtherDate shouldBe false
		own("RSA" to "2027-01-01").dateRow(rsa.copy(algorithm = "DSA"), today).date shouldBe policyDate
	}

	test("a date for a smaller key counts for this one too, and one after the policy's leaves no choice") {
		val later = own("RSA:1000" to "2035-01-01", "RSA:1024" to "2032-01-01").dateRow(rsa, today)
		later.date shouldBe LocalDate(2035, 1, 1)
		later.setByOtherDate shouldBe true

		val earlier = own("RSA:1000" to "2027-01-01").dateRow(rsa, today)
		earlier.date shouldBe policyDate
		earlier.setByOtherDate shouldBe false

		own("RSA:1000" to policyDate.toString()).dateRow(rsa, today).setByOtherDate shouldBe false
		own("RSA:3000" to "2035-01-01").dateRow(rsa, today) shouldBe own().dateRow(rsa, today)
		own("DSA:1000" to "2035-01-01").dateRow(rsa, today) shouldBe own().dateRow(rsa, today)
		own("RSA:1000" to "2035-01-01").dateRow(rsa.copy(keySize = null), today).setByOtherDate shouldBe false
	}

	test("where the policy dates an algorithm by key size, a date for its entry without one can only be earlier") {
		val bare = ExpiringAlgorithm("ECDSA", null, policyDate, latestDate = policyDate)

		own("ECDSA" to "2035-01-01").dateRow(bare, today) shouldBe AlgorithmDateRow(
			algorithm = bare,
			date = policyDate,
			options = listOf(policyDate),
			hasOwnDate = true,
			setByOtherDate = false,
		)
		own("ECDSA" to "2027-01-01").dateRow(bare, today).date shouldBe LocalDate(2027, 1, 1)
	}

	test("a later date than the one that applies is asked about, the policy's own never") {
		val extended = own("RSA:1900" to "2030-01-01").dateRow(rsa, today)
		extended.acceptsLonger(LocalDate(2031, 1, 1)) shouldBe true
		extended.acceptsLonger(LocalDate(2030, 1, 1)) shouldBe false
		extended.acceptsLonger(LocalDate(2029, 1, 1)) shouldBe false
		extended.acceptsLonger(policyDate) shouldBe false

		val shortened = own("RSA:1900" to "2027-01-01").dateRow(rsa, today)
		shortened.acceptsLonger(policyDate) shouldBe false
		shortened.acceptsLonger(LocalDate(2029, 1, 1)) shouldBe true
	}
})
