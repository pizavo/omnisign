package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.replaceFileContents
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

private val logger = KotlinLogging.logger {}

/**
 * [OsSchedulerService] implementation for Linux that manages the daily renewal job as a
 * **systemd user timer**.
 *
 * [install] writes two unit files under `~/.config/systemd/user/`: a `oneshot` `*.service`
 * that runs `omnisign renew`, and a `*.timer` with a daily `OnCalendar` trigger and
 * `Persistent=true`. `Persistent=true` provides missed-run catch-up — a run skipped because
 * the machine was off or asleep at the scheduled time is executed once the timer runs again, and
 * multiple missed activations are coalesced into a single run.
 *
 * The timer runs in the user's own service manager, which systemd starts at their first login and
 * stops when their last session ends, unless lingering is enabled for their account. Without it,
 * the timer neither fires nor catches up while the user is logged out, as on a server they set the
 * job up on over SSH, and a missed run waits for their next login. [install] registers the timer
 * either way, and [needsLingering] tells, through `loginctl`, whether that is so, so that the CLI
 * and the desktop app can warn about it.
 *
 * A log file is checked before anything is registered. The user's service manager opens it
 * itself before every run, and a run whose log file it cannot open fails without OmniSign
 * starting, so nothing would record or report that renewal stopped. [install] therefore refuses
 * a relative path and one the user cannot append to, creating the file and its missing folders
 * when it can. The paths go into the service unit escaped for systemd, and [install] refuses one
 * that a unit cannot hold.
 *
 * An [install] that fails once it has begun to write leaves the job as it was before: one that was set
 * up goes on with its former units, and where there was none, no unit is left behind for
 * [status] to find. [status] asks systemd about the timer, since the file alone does not
 * tell that the timer runs: the user may have disabled it, and systemd refuses a timer whose time it
 * cannot read, as earlier versions wrote for an hour of 24. A timer the user disabled gets its new units and
 * stays disabled, unless [install] is asked to switch the job on.
 *
 * An [uninstall] asks systemd too, once it has told it to stop and disable the timer, and fails without
 * deleting the unit files while the timer still runs, so that it can be tried again. A shell entered with
 * `su` or `sudo -u` often cannot reach the account's service manager, which goes on running the timer all
 * the same while the account lingers or is logged in elsewhere. So where systemd cannot be asked,
 * [uninstall] asks logind, and fails as well when logind knows the account.
 *
 * systemd availability is probed (`systemctl --user`) by [isAvailable] and inside [install],
 * never in the constructor, so constructing this service — for example when the Koin graph is
 * built inside a container that has no systemd — performs no I/O and cannot fail. When systemd
 * is unavailable [install] throws an [IllegalStateException] whose message explains how to
 * schedule `omnisign renew` with another scheduler (cron, supercronic, a Kubernetes
 * CronJob, …).
 *
 * @param startProcess Starts each command this service runs. The DI graph passes [ProcessBuilder.start].
 *   It has no default, so that no spec can start a real command by leaving it out.
 * @param userHome Home folder whose `.config/systemd/user` holds the unit files, the current
 *   user's unless the caller names another; tests do, so that they never touch the user's units.
 * @param systemctl The `systemctl` command this service runs; tests run a stand-in instead, so that
 *   they never reach the user's systemd instance.
 * @param loginctl The `loginctl` command [needsLingering] and [uninstall] run; tests run a stand-in
 *   instead, as they do for [systemctl].
 * @param userName The account that [needsLingering] and [uninstall] ask `loginctl` about, the current
 *   user's unless the caller names another.
 */
class SystemdSchedulerService(
	private val startProcess: (ProcessBuilder) -> Process,
	private val userHome: Path = Path(System.getProperty("user.home")),
	private val systemctl: String = "systemctl",
	private val loginctl: String = "loginctl",
	private val userName: String = System.getProperty("user.name"),
) : OsSchedulerService {

	override fun install(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
		switchOn: Boolean,
	) {
		val logFile = logFilePath?.let { appendableLogFile(it).toString() }
		check(isSystemdAvailable()) {
			noSystemdMessage(cliExecutablePath, runAtHour, runAtMinute, logFile)
		}
		val serviceUnit = renderServiceUnit(cliExecutablePath, logFile)
		val timerUnit = renderTimerUnit(runAtHour, runAtMinute)
		val unitDir = userUnitDir()
		val units = mapOf(unitDir / SERVICE_UNIT to serviceUnit, unitDir / TIMER_UNIT to timerUnit)
		val formerUnits = units.keys.associateWith { if (it.exists()) it.readBytes() else null }
		val formerStatus = status()
		try {
			units.forEach { (unit, contents) -> replaceFileContents(unit, contents.encodeToByteArray()) }
			run(systemctl, "--user", "daemon-reload")
			if (formerStatus == SchedulerStatus.SWITCHED_OFF && !switchOn) return
			run(systemctl, "--user", "enable", TIMER_UNIT)
			run(systemctl, "--user", "start", TIMER_UNIT)
		} catch (e: Exception) {
			try {
				restore(formerUnits, wasOn = formerStatus == SchedulerStatus.INSTALLED)
			} catch (failure: IOException) {
				e.addSuppressed(failure)
			}
			throw e
		}
	}

	/**
	 * Put the job back as it was before an [install] that failed part way: each unit file with its former
	 * contents, or gone where there was none, and the timer running again where the job was switched on, or
	 * disabled where it was not.
	 *
	 * @param formerUnits What each unit file held before, `null` for one that did not exist.
	 * @param wasOn Whether the job was installed and switched on before, as [status] told.
	 * @throws IOException When a unit file cannot be put back.
	 */
	private fun restore(formerUnits: Map<Path, ByteArray?>, wasOn: Boolean) {
		if (!wasOn) runQuietly(systemctl, "--user", "disable", "--now", TIMER_UNIT)
		formerUnits.forEach { (unit, contents) ->
			if (contents == null) unit.deleteIfExists() else replaceFileContents(unit, contents)
		}
		runQuietly(systemctl, "--user", "daemon-reload")
		if (wasOn) {
			runQuietly(systemctl, "--user", "enable", TIMER_UNIT)
			runQuietly(systemctl, "--user", "start", TIMER_UNIT)
		}
	}

	override fun uninstall() {
		runQuietly(systemctl, "--user", "stop", TIMER_UNIT)
		runQuietly(systemctl, "--user", "disable", TIMER_UNIT)
		val active = isTimerActive()
		check(active != true) { STILL_ACTIVE }
		check(active != null || !isServiceManagerRunning()) { OUT_OF_REACH }
		val unitDir = userUnitDir()
		unitDir.resolve(TIMER_UNIT).deleteIfExists()
		unitDir.resolve(SERVICE_UNIT).deleteIfExists()
		runQuietly(systemctl, "--user", "daemon-reload")
	}

	/**
	 * Whether the timer's unit file exists, and whether systemd says that the user switched the timer off, or
	 * that it refuses it for what its file holds, which counts as not installed (see [timerStatus]). Where
	 * systemd says nothing either way, as without a user session, the file alone decides. A timer that is
	 * enabled but was only stopped counts as installed, as systemd starts it again with the user's service
	 * manager, at their next login or, with lingering, at the next boot.
	 */
	override fun status(): SchedulerStatus {
		if (!(userUnitDir() / TIMER_UNIT).exists()) return SchedulerStatus.NOT_INSTALLED
		return try {
			val (exitCode, output) = execute(
				systemctl, "--user", "show", TIMER_UNIT, "--property=LoadState", "--property=UnitFileState",
			)
			timerStatus(exitCode, output) ?: SchedulerStatus.INSTALLED
		} catch (e: IOException) {
			logger.debug(e) { "systemctl is not available on this host" }
			SchedulerStatus.INSTALLED
		}
	}

	/**
	 * What `systemctl --user show` of the timer's `LoadState` and `UnitFileState`, which exited with
	 * [exitCode] and wrote [output], says of the job. It is installed when systemd could load the timer's unit
	 * and its state is one `systemctl is-enabled` counts as enabled, and switched off when the state is another,
	 * as after `systemctl --user disable`. Both are asked for, as a timer whose unit systemd refuses for a
	 * setting in it, and so never starts, still counts as enabled. Nobody switched that one off, and setting the
	 * job up again repairs it, so it counts as not installed.
	 *
	 * @param exitCode The exit code of `systemctl`.
	 * @param output What `systemctl` wrote, its standard error included.
	 * @return The status of the job, or `null` when `systemctl` failed or did not say, so that nothing
	 *   rests on a guess.
	 */
	internal fun timerStatus(exitCode: Int, output: String): SchedulerStatus? {
		if (exitCode != 0) return null
		val properties = output.lines().associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
		val loadState = properties["LoadState"].orEmpty()
		val unitFileState = properties["UnitFileState"].orEmpty()
		return when {
			loadState.isEmpty() -> null
			loadState != "loaded" || unitFileState == UNREADABLE_STATE -> SchedulerStatus.NOT_INSTALLED
			unitFileState.isEmpty() -> null
			unitFileState in ENABLED_STATES -> SchedulerStatus.INSTALLED
			else -> SchedulerStatus.SWITCHED_OFF
		}
	}

	/**
	 * Whether systemd says that the timer is waiting for its next run, or `null` when it cannot be asked
	 * (see [timerActive]). Without `systemctl`, nothing runs it.
	 */
	private fun isTimerActive(): Boolean? =
		try {
			val (exitCode, output) = execute(systemctl, "--user", "show", TIMER_UNIT, "--property=ActiveState")
			timerActive(exitCode, output)
		} catch (e: IOException) {
			logger.debug(e) { "systemctl is not available on this host" }
			false
		}

	/**
	 * Whether `systemctl --user show <timer> --property=ActiveState`, which exited with [exitCode] and
	 * wrote [output], says that the timer is active.
	 *
	 * @param exitCode The exit code of `systemctl`.
	 * @param output What `systemctl` wrote, its standard error included.
	 * @return Whether the timer is active, or `null` when `systemctl` failed, as where it cannot reach the
	 *   user's service manager, or did not say, so that [uninstall] takes neither for a timer that is off.
	 */
	internal fun timerActive(exitCode: Int, output: String): Boolean? {
		if (exitCode != 0) return null
		val state = output.lines().map { it.trim() }.find { it.startsWith("ActiveState=") }?.substringAfter('=')
		return if (state.isNullOrEmpty()) null else state == "active"
	}

	/**
	 * Whether systemd runs the service manager of [userName], and so may run the timer, as `loginctl
	 * show-user` tells by succeeding: logind knows an account only while it is logged in or lingers.
	 * Without `loginctl`, no logind has started one.
	 */
	private fun isServiceManagerRunning(): Boolean =
		try {
			execute(loginctl, "show-user", userName, "--property=State").first == 0
		} catch (e: IOException) {
			logger.debug(e) { "loginctl is not available on this host" }
			false
		}

	/**
	 * Whether a usable systemd user instance is reachable, without which [install] fails, as in
	 * containers, on WSL without systemd and on distributions without systemd.
	 */
	override fun isAvailable(): Boolean = isSystemdAvailable()

	/**
	 * Whether lingering is off for [userName], so that the timer stops while they are logged out, as
	 * `loginctl show-user` tells (see [lingeringOff]). A system without `loginctl` says nothing either
	 * way, and gives false.
	 */
	override fun needsLingering(): Boolean =
		try {
			val (exitCode, output) = execute(loginctl, "show-user", userName, "--property=Linger")
			lingeringOff(exitCode, output)
		} catch (e: IOException) {
			logger.debug(e) { "loginctl is not available on this host" }
			false
		}

	/**
	 * Whether `loginctl show-user <user> --property=Linger`, which exited with [exitCode] and wrote
	 * [output], says that lingering is off for the user: it succeeded, and one of its lines is
	 * `Linger=no`. A failure, as for a user logind does not know, and any other answer say nothing
	 * either way, and give false, so that no warning rests on a guess.
	 *
	 * @param exitCode The exit code of `loginctl`.
	 * @param output What `loginctl` wrote, its standard error included.
	 * @return `true` when lingering is off for the user.
	 */
	internal fun lingeringOff(exitCode: Int, output: String): Boolean =
		exitCode == 0 && output.lineSequence().any { it.trim() == "Linger=no" }

	/**
	 * Render the `oneshot` service unit that runs `omnisign renew`.
	 *
	 * The executable's path is quoted, and a `%` in either path is doubled, as systemd would take
	 * it for a specifier. Nothing else needs escaping: systemd expands no variable in the path of
	 * the executable it runs, and reads no quote or escape in an `append:` path. It refuses outright
	 * an executable whose path holds a quote, a backslash or a control character, so such a path is
	 * refused here, before any unit is written.
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable.
	 * @param logFilePath Optional log file, as [install] checked it; when set, stdout and stderr are
	 *   appended to it.
	 * @return The full contents of the `*.service` unit file.
	 * @throws IllegalArgumentException When systemd cannot run an executable at [cliExecutablePath].
	 */
	internal fun renderServiceUnit(cliExecutablePath: String, logFilePath: String?): String {
		require(cliExecutablePath.none { it < ' ' || it == '\u007F' || it in "\"'\\" }) {
			"systemd cannot run OmniSign from a path that holds a quote, a backslash or a control " +
				"character: \"$cliExecutablePath\". Install OmniSign in a folder whose path has none."
		}
		return buildString {
			appendLine("[Unit]")
			appendLine("Description=OmniSign daily archival re-timestamping")
			appendLine()
			appendLine("[Service]")
			appendLine("Type=oneshot")
			appendLine("ExecStart=\"${cliExecutablePath.escapeSpecifiers()}\" renew")
			if (logFilePath != null) {
				appendLine("StandardOutput=append:${logFilePath.escapeSpecifiers()}")
				appendLine("StandardError=append:${logFilePath.escapeSpecifiers()}")
			}
		}
	}

	/**
	 * Render the timer unit with a daily trigger and missed-run catch-up.
	 *
	 * @param runAtHour Hour of day (0–23) for the daily run.
	 * @param runAtMinute Minute (0–59) for the daily run.
	 * @return The full contents of the `*.timer` unit file.
	 */
	internal fun renderTimerUnit(runAtHour: Int, runAtMinute: Int): String =
		buildString {
			appendLine("[Unit]")
			appendLine("Description=OmniSign daily archival re-timestamping timer")
			appendLine()
			appendLine("[Timer]")
			appendLine("OnCalendar=*-*-* ${clockTime(runAtHour, runAtMinute)}:00")
			appendLine("Persistent=true")
			appendLine()
			appendLine("[Install]")
			appendLine("WantedBy=timers.target")
		}

	/**
	 * Build the actionable error shown when no usable systemd user instance is found.
	 *
	 * The message names the likely environments (containers, WSL, non-systemd distros) and
	 * prints both the bare `omnisign renew` command and a ready-to-paste crontab line, so the
	 * user can wire renewal into whatever scheduler their platform provides. Both quote the
	 * paths for the shell where it would otherwise change them.
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable.
	 * @param runAtHour Hour of day (0–23) used in the example crontab line.
	 * @param runAtMinute Minute (0–59) used in the example crontab line.
	 * @param logFilePath Optional log file reflected in the example crontab line.
	 * @return The multi-line error message.
	 */
	internal fun noSystemdMessage(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
	): String =
		buildString {
			appendLine("OmniSign's automatic scheduler requires systemd, but no usable user")
			appendLine("instance was found (systemctl --user is unavailable). This is expected in")
			appendLine("containers, on WSL without systemd, and on non-systemd distributions.")
			appendLine()
			appendLine("To schedule renewal yourself, run this command once per day with whatever")
			appendLine("scheduler your platform provides (cron, supercronic, a Kubernetes CronJob, …):")
			appendLine()
			appendLine("\t${cliExecutablePath.shellWord()} renew")
			appendLine()
			appendLine("For example, a crontab line that runs daily at ${clockTime(runAtHour, runAtMinute)}:")
			appendLine()
			append("\t${manualCronLine(cliExecutablePath, runAtHour, runAtMinute, logFilePath)}")
		}

	/**
	 * Build an example crontab line that runs `omnisign renew` at the configured time.
	 *
	 * Each path is one shell word, quoted where the shell would change it, and with each `%` escaped
	 * outside the quotes, as cron ends the command at a bare `%`.
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable.
	 * @param runAtHour Hour of day (0–23) for the daily run.
	 * @param runAtMinute Minute (0–59) for the daily run.
	 * @param logFilePath Optional log file appended via shell redirection.
	 * @return A single crontab line (no trailing newline).
	 */
	internal fun manualCronLine(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
	): String {
		val redirect = if (logFilePath != null) " >> ${logFilePath.cronWord()} 2>&1" else ""
		return "$runAtMinute $runAtHour * * * ${cliExecutablePath.cronWord()} renew$redirect"
	}

	/**
	 * Check the log file each run's output is to be appended to, and return the path to write into
	 * the service unit.
	 *
	 * The user's service manager opens the file itself, as the user, before it starts
	 * `omnisign renew`, and a run whose file it cannot open fails with status 209/STDOUT without
	 * OmniSign starting, so nothing would record or report the failure; the shell a cron line starts
	 * fails the same way on its redirection. The path must therefore be absolute, as systemd ignores
	 * a relative one, and must stay on its unit file line as written: it may hold no control
	 * character and may not end with a space, which systemd strips, or with a backslash, which joins
	 * the next line to it. The file is then created with its missing folders and opened for
	 * appending, with nothing appended, which leaves what it holds untouched, so that a path the
	 * user cannot write to is refused while the job is registered. The path is normalized first, as
	 * systemd also ignores one with a `..` segment.
	 *
	 * @param logFilePath The log file as the user gave it.
	 * @return The normalized log file, which now exists and can be appended to.
	 * @throws IllegalArgumentException When the path breaks one of these rules, or the file cannot
	 *   be created or opened for appending; the message names the path and why it was refused, and
	 *   suggests a path under the user's home.
	 */
	private fun appendableLogFile(logFilePath: String): Path {
		val staysOnItsLine = logFilePath.none { it < ' ' || it == '\u007F' } &&
			!logFilePath.endsWith(' ') && !logFilePath.endsWith('\\')
		require(staysOnItsLine) {
			"A systemd unit cannot hold a renewal log file path with a control character in it, or one " +
				"that ends with a space or a backslash: \"$logFilePath\"."
		}
		val path = Path(logFilePath)
		require(path.isAbsolute) {
			"The renewal log file must be an absolute path, such as ${suggestedLogFile()}, not \"$logFilePath\"."
		}
		val logFile = path.normalize()
		try {
			logFile.parent?.createDirectories()
			logFile.writeBytes(ByteArray(0), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
		} catch (e: IOException) {
			val reason = when (e) {
				is AccessDeniedException -> "permission denied"
				is FileAlreadyExistsException -> "${e.file} is not a folder"
				else -> e.message ?: e.javaClass.simpleName
			}
			throw IllegalArgumentException(
				"The renewal log file $logFile cannot be written to ($reason). Every run would fail before " +
					"OmniSign starts, as its output could not be saved. Choose a file you can write to, such " +
					"as ${suggestedLogFile()}.",
				e,
			)
		}
		return logFile
	}

	/**
	 * The log file offered when the user's one cannot be used: `renew.log` in OmniSign's folder of
	 * the XDG state directory under [userHome], which the user can create and write to.
	 */
	private fun suggestedLogFile(): Path = userHome / ".local" / "state" / "omnisign" / "renew.log"

	/**
	 * Resolve the systemd user unit directory under [userHome].
	 *
	 * @return The `~/.config/systemd/user` path.
	 */
	private fun userUnitDir(): Path = userHome / ".config" / "systemd" / "user"

	/**
	 * Probe whether a usable systemd user instance is reachable.
	 *
	 * Uses `systemctl --user show-environment`, which exits zero only when the per-user
	 * systemd manager is running and reachable. Returns `false` when `systemctl` is absent
	 * (the binary cannot be started) or the user bus is unavailable.
	 *
	 * @return `true` when a systemd user timer can be installed.
	 */
	private fun isSystemdAvailable(): Boolean =
		try {
			execute(systemctl, "--user", "show-environment").first == 0
		} catch (e: IOException) {
			logger.debug(e) { "systemctl is not available on this host" }
			false
		}

	/**
	 * Run a command to its end.
	 *
	 * @param args The command and its arguments.
	 * @return Its exit code, and what it wrote to standard output and standard error.
	 * @throws IOException When it cannot be started.
	 */
	private fun execute(vararg args: String): Pair<Int, String> {
		val process = startProcess(ProcessBuilder(*args).redirectErrorStream(true))
		val output = process.inputStream.bufferedReader().readText()
		return process.waitFor() to output
	}

	/**
	 * Run a command and fail with its captured output when the exit code is non-zero.
	 *
	 * @param args The command and its arguments.
	 */
	private fun run(vararg args: String) {
		val (exitCode, output) = execute(*args)
		if (exitCode != 0) {
			error("systemctl command failed (exit $exitCode): ${args.joinToString(" ")}\n$output")
		}
	}

	/**
	 * Run a best-effort command, logging and swallowing any failure.
	 *
	 * Used for teardown steps (disable, daemon-reload) that must not abort [uninstall] when
	 * the timer was already gone or systemd is no longer reachable, and for those of [restore], which
	 * must not hide why [install] failed.
	 *
	 * @param args The command and its arguments.
	 */
	private fun runQuietly(vararg args: String) {
		try {
			execute(*args)
		} catch (e: Exception) {
			logger.debug(e) { "Ignoring failure of best-effort command: ${args.joinToString(" ")}" }
		}
	}

	/**
	 * This string with each `%` doubled, which a systemd unit reads back as a single `%` where it
	 * would otherwise take it for a specifier.
	 */
	private fun String.escapeSpecifiers(): String = replace("%", "%%")

	/**
	 * This string as one POSIX shell word: as it is when it holds only characters the shell takes
	 * literally, otherwise in single quotes, with each single quote in it written as `'\''`.
	 */
	private fun String.shellWord(): String =
		if (isNotEmpty() && all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/._-+:@," }) {
			this
		} else {
			"'" + replace("'", "'\\''") + "'"
		}

	/**
	 * This string as one word of a crontab command: its [shellWord], with each `%` taken out of the
	 * quotes and escaped, as cron turns a bare `%` into a line break and drops the backslash of `\%`.
	 */
	private fun String.cronWord(): String = shellWord().replace("%", "'\\%'")

	companion object {
		/** File name of the generated systemd timer unit. */
		private const val TIMER_UNIT = "${OsSchedulerService.JOB_TAG}.timer"

		/** File name of the generated systemd service unit. */
		private const val SERVICE_UNIT = "${OsSchedulerService.JOB_TAG}.service"

		/** Why [uninstall] fails while systemd goes on running the timer. */
		private const val STILL_ACTIVE =
			"systemd still runs its timer, so its files were left in place; stop the timer with " +
				"`systemctl --user stop $TIMER_UNIT`, which says why systemd refuses, and try again"

		/** Why [uninstall] fails where systemd runs the account's services but cannot be asked about the timer. */
		private const val OUT_OF_REACH =
			"systemd runs this account's services but cannot be reached from here, so it may still run the " +
				"timer, and its files were left in place; run the command in a login session of the account's " +
				"own, or with `XDG_RUNTIME_DIR=/run/user/$(id -u)` set"

		/** The states of a unit file for which `systemctl is-enabled` succeeds. */
		private val ENABLED_STATES = setOf("enabled", "enabled-runtime", "static", "alias", "indirect", "generated")

		/** The state of a unit file that systemd cannot read. */
		private const val UNREADABLE_STATE = "bad"
	}
}
