package cz.pizavo.omnisign.domain.model.value

import kotlinx.datetime.LocalDate
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.DayOfWeekNames
import kotlinx.datetime.format.MonthNames
import kotlinx.datetime.format.Padding
import kotlinx.datetime.format.char
import kotlinx.serialization.Serializable

/**
 * Selectable date-display format for the UI.
 *
 * [SYSTEM] keeps the app's default long, readable style in the UI language: Czech and Slovak name
 * the day and the month in that language, and every other language, or none, in English. The
 * remaining entries are the common regional numeric patterns (language-neutral). Only the date
 * portion differs — [InstantFormatter] appends the time and UTC offset uniformly regardless of the
 * chosen format.
 *
 * Serialized by entry name (the patterns are implementation detail and never persisted), so the
 * enum is safe to store in [FormatPreferences] and reload across the CLI, desktop, and web.
 *
 * @property displayPattern Short, language-neutral hint for the format — a mask like `dd/mm/yyyy` for
 *   the numeric entries, or a brief description for [SYSTEM]. Surfaced by the CLI's `config date-format`
 *   listing and the desktop format dropdown.
 */
@Serializable
enum class DateFormat(
	private val englishPattern: DateTimeFormat<LocalDate>,
	val displayPattern: String,
	private val czechPattern: DateTimeFormat<LocalDate> = englishPattern,
	private val slovakPattern: DateTimeFormat<LocalDate> = englishPattern,
) {

	/**
	 * Long, readable style in the UI language — the app default: `Sat, 14 March 2026` in English,
	 * `so 14. března 2026` in Czech and `so 14. marca 2026` in Slovak, the month in the genitive.
	 */
	SYSTEM(
		LocalDate.Format {
			dayOfWeek(DayOfWeekNames.ENGLISH_ABBREVIATED)
			chars(", ")
			day(Padding.NONE)
			char(' ')
			monthName(MonthNames.ENGLISH_FULL)
			char(' ')
			year(Padding.NONE)
		},
		"long readable",
		czechPattern = LocalDate.Format {
			dayOfWeek(DayOfWeekNames("po", "út", "st", "čt", "pá", "so", "ne"))
			char(' ')
			day(Padding.NONE)
			chars(". ")
			monthName(
				MonthNames(
					"ledna", "února", "března", "dubna", "května", "června",
					"července", "srpna", "září", "října", "listopadu", "prosince",
				),
			)
			char(' ')
			year(Padding.NONE)
		},
		slovakPattern = LocalDate.Format {
			dayOfWeek(DayOfWeekNames("po", "ut", "st", "št", "pi", "so", "ne"))
			char(' ')
			day(Padding.NONE)
			chars(". ")
			monthName(
				MonthNames(
					"januára", "februára", "marca", "apríla", "mája", "júna",
					"júla", "augusta", "septembra", "októbra", "novembra", "decembra",
				),
			)
			char(' ')
			year(Padding.NONE)
		},
	),

	/** Day/month/year with slashes, e.g. `14/03/2026`. */
	DMY_SLASH(LocalDate.Format {
		day()
		char('/')
		monthNumber()
		char('/')
		year()
	}, "dd/mm/yyyy"),

	/** Day.month.year with dots, e.g. `14.03.2026`. */
	DMY_DOT(LocalDate.Format {
		day()
		char('.')
		monthNumber()
		char('.')
		year()
	}, "dd.mm.yyyy"),

	/** Month/day/year with slashes, e.g. `03/14/2026`. */
	MDY_SLASH(LocalDate.Format {
		monthNumber()
		char('/')
		day()
		char('/')
		year()
	}, "mm/dd/yyyy"),

	/** ISO 8601 year-month-day with dashes, e.g. `2026-03-14`. */
	ISO_8601(LocalDate.Format {
		year()
		char('-')
		monthNumber()
		char('-')
		day()
	}, "yyyy-mm-dd");

	/**
	 * The pattern this format renders a date with in [language].
	 *
	 * Only the primary subtag of the tag counts, so `cs-CZ` reads as Czech. Czech and Slovak have
	 * patterns of their own; any other language, or `null`, gets the English one, as the CLI and the
	 * logs do, which pass no language.
	 *
	 * @param language BCP 47 tag of the UI language, such as `cs`, `sk-SK` or `en`, or `null`.
	 */
	internal fun pattern(language: String?): DateTimeFormat<LocalDate> =
		when (language?.substringBefore('-')?.substringBefore('_')?.lowercase()) {
			"cs" -> czechPattern
			"sk" -> slovakPattern
			else -> englishPattern
		}
}
