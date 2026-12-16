package cz.pizavo.omnisign.domain.model.value

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Verifies the regional numeric [DateFormat] patterns, that [DateFormat.SYSTEM] names the day and the month in the UI
 * language it is given, and that the time/offset suffix is preserved across formats.
 */
class DateFormatTest : FunSpec({

	val utc = TimeZone.UTC
	val instant = Instant.parse("2026-03-14T10:05:09Z")

	test("each DateFormat renders the date portion as expected") {
		instant.formatDate(utc, DateFormat.SYSTEM) shouldBe "Sat, 14 March 2026"
		instant.formatDate(utc, DateFormat.DMY_SLASH) shouldBe "14/03/2026"
		instant.formatDate(utc, DateFormat.DMY_DOT) shouldBe "14.03.2026"
		instant.formatDate(utc, DateFormat.MDY_SLASH) shouldBe "03/14/2026"
		instant.formatDate(utc, DateFormat.ISO_8601) shouldBe "2026-03-14"
	}

	test("formatDateTime keeps the time and UTC offset regardless of the date format") {
		instant.formatDateTime(utc, DateFormat.DMY_DOT) shouldBe "14.03.2026, 10:05:09 (Z)"
		instant.formatDateTime(utc, DateFormat.ISO_8601) shouldBe "2026-03-14, 10:05:09 (Z)"
	}

	test("the System default format writes the day, a dot and the month's genitive in Czech and Slovak") {
		val prague = TimeZone.of("+01:00")
		val tenAm = Instant.parse("2026-03-14T09:00:00Z")

		tenAm.formatDateTime(prague, DateFormat.SYSTEM, "en") shouldBe "Sat, 14 March 2026, 10:00:00 (+01:00)"
		tenAm.formatDateTime(prague, DateFormat.SYSTEM, "cs") shouldBe "so 14. března 2026, 10:00:00 (+01:00)"
		tenAm.formatDateTime(prague, DateFormat.SYSTEM, "sk") shouldBe "so 14. marca 2026, 10:00:00 (+01:00)"
		Instant.parse("2026-01-02T03:04:05Z").formatDate(utc, DateFormat.SYSTEM, "cs") shouldBe "pá 2. ledna 2026"
	}

	test("the System default format names every day of the week in Czech and Slovak") {
		val week = (0..6).map { Instant.parse("2026-03-09T12:00:00Z") + it.days }

		week.map { it.formatDate(utc, DateFormat.SYSTEM, "cs").substringBefore(' ') } shouldBe
			listOf("po", "út", "st", "čt", "pá", "so", "ne")
		week.map { it.formatDate(utc, DateFormat.SYSTEM, "sk").substringBefore(' ') } shouldBe
			listOf("po", "ut", "st", "št", "pi", "so", "ne")
	}

	test("the System default format names every month in the genitive in Czech and Slovak") {
		val year = (1..12).map { LocalDate(2026, it, 1).atStartOfDayIn(utc) }

		year.map { it.formatDate(utc, DateFormat.SYSTEM, "cs").split(' ')[2] } shouldBe listOf(
			"ledna", "února", "března", "dubna", "května", "června",
			"července", "srpna", "září", "října", "listopadu", "prosince",
		)
		year.map { it.formatDate(utc, DateFormat.SYSTEM, "sk").split(' ')[2] } shouldBe listOf(
			"januára", "februára", "marca", "apríla", "mája", "júna",
			"júla", "augusta", "septembra", "októbra", "novembra", "decembra",
		)
	}

	test("only the primary language subtag counts, and any other language or none writes English") {
		val languages = listOf("cs-CZ", "sk_SK", "SK", "de-DE", "csb", null)

		languages.associateWith { instant.formatDate(utc, DateFormat.SYSTEM, it) } shouldBe mapOf(
			"cs-CZ" to "so 14. března 2026",
			"sk_SK" to "so 14. marca 2026",
			"SK" to "so 14. marca 2026",
			"de-DE" to "Sat, 14 March 2026",
			"csb" to "Sat, 14 March 2026",
			null to "Sat, 14 March 2026",
		)
	}

	test("the numeric formats ignore the language") {
		for (format in DateFormat.entries - DateFormat.SYSTEM) {
			for (language in listOf("cs", "sk")) {
				instant.formatDateTime(utc, format, language) shouldBe instant.formatDateTime(utc, format)
			}
		}
	}
})
