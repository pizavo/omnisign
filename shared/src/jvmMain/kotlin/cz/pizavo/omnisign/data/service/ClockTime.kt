package cz.pizavo.omnisign.data.service

/**
 * The time of day the renewal job starts at as `HH:mm`, as both systemd's `OnCalendar` and Task Scheduler's `-At`
 * read it.
 *
 * It is written digit by digit rather than with `String.format`, which writes the digits of the user's regional
 * format: under Arabic, Persian, Bengali or Marathi settings `%02d` gives `٠٢`, which neither scheduler reads.
 *
 * @param hour Hour of the day (0–23).
 * @param minute Minute of the hour (0–59).
 * @return The time in ASCII digits, each part two digits wide.
 */
internal fun clockTime(hour: Int, minute: Int): String =
	"${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
