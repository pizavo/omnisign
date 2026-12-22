package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.clikt.parameters.types.restrictTo
import kotlin.io.path.isExecutable

/**
 * The options of `schedule install`: the program the daily renewal job starts, the time it starts it at and the
 * log file it appends to.
 *
 * The OS scheduler would take any of them as they are, and only the run would fail, every day and without anybody
 * watching, so each is checked while the command line is read, before anything is registered or stored:
 *
 * - an hour outside 0-23 or a minute outside 0-59 is refused, as systemd, for one, cannot read a time such as
 *   `24:00` and would never start the job;
 * - a program that does not exist, is a directory or may not be run by the user is refused, and so is a log file
 *   that names a directory;
 * - a relative path is made absolute against the directory the command runs in ([toStoredPath]), since the scheduler
 *   starts the job in a directory of its own, `/` on macOS and `System32` on Windows, where the path would name
 *   another file or none.
 *
 * They are a group of their own, rather than part of the command, so that a spec can read them without a command
 * that registers a job.
 */
class ScheduleInstallOptions : OptionGroup() {

	private val givenCliPath by option(
		"--cli-path",
		help = "Path to the omnisign binary, which must exist; a relative one is read from the current directory. " +
			"Auto-detected when omitted (may fail for java -jar invocations)."
	).path(mustExist = true, canBeDir = false).validate {
		require(it.isExecutable()) { "\"$it\" is not a program you can run, so the job could not start it." }
	}

	/** Hour of the day the job runs at, from 0 to 23. */
	val hour by option(
		"--hour",
		help = "Hour of day (0-23) at which the daily job runs. Default: 2"
	).int().restrictTo(0..23).default(2)

	/** Minute of the hour the job runs at, from 0 to 59. */
	val minute by option(
		"--minute",
		help = "Minute (0-59) at which the daily job runs. Default: 0"
	).int().restrictTo(0..59).default(0)

	private val givenLogFile by option(
		"--log-file",
		help = "Path to an append-only log file for renewal run output; a relative one is read from the current " +
			"directory."
	).path(canBeDir = false)

	/** Absolute path of the program the job starts, or `null` when it is to be detected. */
	val cliPath: String? get() = givenCliPath?.toStoredPath()

	/** Absolute path of the log file the job appends to, or `null` when it writes none. */
	val logFile: String? get() = givenLogFile?.toStoredPath()
}
