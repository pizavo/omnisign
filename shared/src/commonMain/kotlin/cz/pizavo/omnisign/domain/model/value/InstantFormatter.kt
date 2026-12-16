package cz.pizavo.omnisign.domain.model.value

import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format.char
import kotlinx.datetime.offsetIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * Formats [kotlin.time.Instant] values into human-readable date/time strings.
 *
 * Uses the system default [TimeZone] for conversion so that times appear local to the user. The
 * date portion is rendered with the chosen [DateFormat] (defaulting to [DateFormat.SYSTEM], the
 * long readable style) in the given UI language, which only [DateFormat.SYSTEM] names days and
 * months in; the time and UTC offset are appended uniformly. Separate functions are provided for
 * date-only and full date-time representations.
 */
object InstantFormatter {

	private val TIME_FORMAT = LocalTime.Format {
		hour()
		char(':')
		minute()
		char(':')
		second()
	}

	/**
	 * Format an [Instant] as a full date-time string in the system default timezone.
	 *
	 * Example output (with [DateFormat.SYSTEM]): `Sat, 14 March 2026, 10:00:00 (+01:00)`, or
	 * `so 14. března 2026, 10:00:00 (+01:00)` with the language `cs`.
	 *
	 * @param instant Point in time to format.
	 * @param timeZone Optional timezone override; defaults to [TimeZone.currentSystemDefault].
	 * @param dateFormat Date portion style; defaults to [DateFormat.SYSTEM].
	 * @param language BCP 47 tag of the UI language the date is shown in, or `null`, the default, for
	 *   English; see [DateFormat.pattern].
	 */
	fun formatDateTime(
		instant: Instant,
		timeZone: TimeZone = TimeZone.currentSystemDefault(),
		dateFormat: DateFormat = DateFormat.SYSTEM,
		language: String? = null,
	): String {
		val local = instant.toLocalDateTime(timeZone)
		val offset = instant.offsetIn(timeZone)
		return "${dateFormat.pattern(language).format(local.date)}, ${TIME_FORMAT.format(local.time)} ($offset)"
	}

	/**
	 * Format an [Instant] as a date-only string in the system default timezone.
	 *
	 * Example output (with [DateFormat.SYSTEM]): `Sat, 14 March 2026`, or `so 14. března 2026` with
	 * the language `cs`.
	 *
	 * @param instant Point in time to format.
	 * @param timeZone Optional timezone override; defaults to [TimeZone.currentSystemDefault].
	 * @param dateFormat Date style; defaults to [DateFormat.SYSTEM].
	 * @param language BCP 47 tag of the UI language the date is shown in, or `null`, the default, for
	 *   English; see [DateFormat.pattern].
	 */
	fun formatDate(
		instant: Instant,
		timeZone: TimeZone = TimeZone.currentSystemDefault(),
		dateFormat: DateFormat = DateFormat.SYSTEM,
		language: String? = null,
	): String = dateFormat.pattern(language).format(instant.toLocalDateTime(timeZone).date)
}

/**
 * Format this [Instant] as a full date-time string in the system default timezone.
 *
 * @see InstantFormatter.formatDateTime
 */
fun Instant.formatDateTime(
	timeZone: TimeZone = TimeZone.currentSystemDefault(),
	dateFormat: DateFormat = DateFormat.SYSTEM,
	language: String? = null,
): String = InstantFormatter.formatDateTime(this, timeZone, dateFormat, language)

/**
 * Format this [Instant] as a date-only string in the system default timezone.
 *
 * @see InstantFormatter.formatDate
 */
fun Instant.formatDate(
	timeZone: TimeZone = TimeZone.currentSystemDefault(),
	dateFormat: DateFormat = DateFormat.SYSTEM,
	language: String? = null,
): String = InstantFormatter.formatDate(this, timeZone, dateFormat, language)
