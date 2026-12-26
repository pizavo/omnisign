package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.replaceFileContents
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * [OsSchedulerService] implementation for macOS that manages the daily renewal job as a
 * **launchd LaunchAgent**.
 *
 * [install] writes a property list to `~/Library/LaunchAgents/<label>.plist` with a
 * `StartCalendarInterval` trigger and loads it into the current user's GUI domain via
 * `launchctl bootstrap`. Running as a LaunchAgent rather than a system LaunchDaemon needs no
 * root privileges.
 *
 * launchd catches up only a run missed while the Mac slept: it runs the job once when the Mac
 * wakes, however many intervals it slept through. A run missed while the Mac was off, or while the
 * user was logged out and the agent was not loaded, waits for the next scheduled time instead, so
 * the agent also sets `RunAtLoad`: launchd then runs it each time it loads it, at every login and
 * when [install] loads it, which makes up such a run at the next login.
 *
 * Unloading an agent stops the run it is in, and the desktop app calls [install] on every save of its
 * settings, so [install] leaves an agent alone that is loaded with the same property list already. A
 * changed one cannot take effect without loading the agent again, which stops a run in progress; the
 * run `RunAtLoad` starts at once then takes it up. launchd loads no agent whose run is still ending, so
 * [install] waits for that. An [install] that fails puts the former property list back, or leaves none
 * where there was none, as launchd would load the new one at the next login though the install was
 * reported as failed. Where the former agent is unloaded and cannot be loaded again, the failure says
 * that the job does not run before the next login.
 *
 * The user switches the job off with `launchctl disable`, after which launchd refuses to load the agent.
 * launchd keeps that mark apart from the property list, so it outlives the list and an [uninstall]. [install]
 * only writes the property list of a job that is switched off, unless it is asked to switch the job on. It then
 * takes the mark away before it loads the agent, as it does where a mark is left but no job, and an [install]
 * that fails after that puts the mark back.
 *
 * An [uninstall] stops a run in progress and waits for its end too, and fails without deleting the property
 * list when launchd still has the agent loaded after that, so that [status] goes on finding the job.
 *
 * @param startProcess Starts each command this service runs. The DI graph passes [ProcessBuilder.start].
 *   It has no default, so that no spec can start a real command by leaving it out.
 * @param userHome Home folder whose `Library/LaunchAgents` holds the property list, the current user's
 *   unless the caller names another; tests do, so that they never touch the user's agents.
 * @param unloadTimeout How long [install] and [uninstall] wait for the run of an agent they unload to end,
 *   before [install] asks launchd to load the agent all the same and [uninstall] fails.
 */
class LaunchdSchedulerService(
	private val startProcess: (ProcessBuilder) -> Process,
	private val userHome: Path = Path(System.getProperty("user.home")),
	private val unloadTimeout: Duration = 30.seconds,
) : OsSchedulerService {

	override fun install(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
		switchOn: Boolean,
	) {
		val plist = plistPath()
		val contents = renderPlist(cliExecutablePath, runAtHour, runAtMinute, logFilePath).encodeToByteArray()
		val formerContents = if (plist.exists()) plist.readBytes() else null
		val domain = "gui/${currentUid()}"
		val wasSwitchedOff = isSwitchedOff(domain)
		if (wasSwitchedOff && !switchOn && formerContents != null) {
			replaceFileContents(plist, contents)
			return
		}
		val wasLoaded = isLoaded(domain)
		if (wasSwitchedOff) run("launchctl", "enable", "$domain/$LAUNCHD_LABEL")
		if (wasLoaded && contents.contentEquals(formerContents)) return
		try {
			replaceFileContents(plist, contents)
			unload(domain)
			run("launchctl", "bootstrap", domain, plist.toString())
		} catch (e: Exception) {
			val failure = runCatching { restore(formerContents, domain.takeIf { wasLoaded }) }.exceptionOrNull()
			if (wasSwitchedOff) runCatching { execute("launchctl", "disable", "$domain/$LAUNCHD_LABEL") }
			if (failure == null) throw e
			e.addSuppressed(failure)
			if (!wasLoaded || wasSwitchedOff || runCatching { isLoaded(domain) }.getOrDefault(false)) throw e
			throw IllegalStateException("${e.message.orEmpty().trimEnd()}\n$FORMER_JOB_NOT_LOADED", e)
		}
	}

	/**
	 * Unload the agent, which stops a run it is in, and wait until launchd has let go of it, for up to
	 * [unloadTimeout]. `launchctl bootout` can return while the run is still ending, and until it has ended
	 * launchd refuses to load the agent again, the changed one and the former one alike.
	 *
	 * @param domain The user's launchd domain, `gui/<uid>`.
	 * @return `true` once launchd has the agent loaded no more, or never had it, and `false` when it still
	 *   has it after [unloadTimeout].
	 * @throws IOException When `launchctl` cannot be started.
	 */
	private fun unload(domain: String): Boolean {
		val since = TimeSource.Monotonic.markNow()
		while (execute("launchctl", "bootout", "$domain/$LAUNCHD_LABEL").first == STILL_ENDING || isLoaded(domain)) {
			if (since.elapsedNow() >= unloadTimeout) return false
			Thread.sleep(UNLOAD_POLL_MILLIS)
		}
		return true
	}

	/**
	 * Put the property list back as it was before an [install] that failed part way, or delete it where
	 * there was none, and load the agent again where it was loaded before.
	 *
	 * @param formerContents What the property list held before, or `null` when there was none.
	 * @param domain The launchd domain the agent was loaded in, or `null` when it was not loaded.
	 * @throws IOException When the property list cannot be put back, or `launchctl` cannot be started.
	 * @throws IllegalStateException When launchd does not load the former agent, also because the install
	 *   never got to unload it.
	 */
	private fun restore(formerContents: ByteArray?, domain: String?) {
		val plist = plistPath()
		if (formerContents == null) {
			plist.deleteIfExists()
			return
		}
		replaceFileContents(plist, formerContents)
		if (domain != null) run("launchctl", "bootstrap", domain, plist.toString())
	}

	override fun uninstall() {
		val domain = "gui/${currentUid()}"
		val unloaded = try {
			unload(domain)
		} catch (e: IOException) {
			logger.debug(e) { "launchctl is not available on this host" }
			true
		}
		check(unloaded) {
			"launchd still has it loaded, so its property list was left in place; unload it with " +
				"`launchctl bootout $domain/$LAUNCHD_LABEL`, which says why launchd refuses, and try again"
		}
		plistPath().deleteIfExists()
	}

	/**
	 * Whether the agent's property list exists, which launchd loads at every login, so the job counts as
	 * installed also while the agent is not loaded, and whether launchd says that the agent is switched off (see
	 * [isSwitchedOff]).
	 */
	override fun status(): SchedulerStatus {
		if (!plistPath().exists()) return SchedulerStatus.NOT_INSTALLED
		val switchedOff = try {
			isSwitchedOff("gui/${currentUid()}")
		} catch (e: IOException) {
			logger.debug(e) { "launchctl is not available on this host" }
			false
		}
		return if (switchedOff) SchedulerStatus.SWITCHED_OFF else SchedulerStatus.INSTALLED
	}

	/**
	 * Whether `launchctl print-disabled` lists the agent as switched off in [domain]. It lists services with
	 * `true` or, in newer versions of macOS, `disabled` for one that is off, and `false` or `enabled` for one
	 * that was switched on. When it fails, nothing says that the agent is off.
	 *
	 * @param domain The user's launchd domain, `gui/<uid>`.
	 * @throws IOException When `launchctl` cannot be started.
	 */
	private fun isSwitchedOff(domain: String): Boolean {
		val (exitCode, services) = execute("launchctl", "print-disabled", domain)
		val mark = services.lineSequence().map { it.trim() }.find { it.startsWith("\"$LAUNCHD_LABEL\"") }
		return exitCode == 0 && mark?.substringAfter("=>")?.trim() in SWITCHED_OFF_MARKS
	}

	/**
	 * Whether launchd has the agent loaded in [domain], as `launchctl print` tells by succeeding.
	 *
	 * @param domain The user's launchd domain, `gui/<uid>`.
	 */
	private fun isLoaded(domain: String): Boolean =
		execute("launchctl", "print", "$domain/$LAUNCHD_LABEL").first == 0

	/**
	 * Render the LaunchAgent property list: the daily `StartCalendarInterval` trigger, and
	 * `RunAtLoad`, which makes launchd run the job whenever it loads the agent, so that a run missed
	 * while the Mac was off is made up at the next login (see the class description).
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable.
	 * @param runAtHour Hour of day (0–23) for the daily run.
	 * @param runAtMinute Minute (0–59) for the daily run.
	 * @param logFilePath Optional log file; when set, stdout and stderr are written to it.
	 * @return The full contents of the `.plist` file.
	 */
	internal fun renderPlist(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
	): String =
		buildString {
			appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
			appendLine("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">")
			appendLine("<plist version=\"1.0\">")
			appendLine("<dict>")
			appendLine("\t<key>Label</key>")
			appendLine("\t<string>$LAUNCHD_LABEL</string>")
			appendLine("\t<key>ProgramArguments</key>")
			appendLine("\t<array>")
			appendLine("\t\t<string>${cliExecutablePath.escapeXml()}</string>")
			appendLine("\t\t<string>renew</string>")
			appendLine("\t</array>")
			appendLine("\t<key>StartCalendarInterval</key>")
			appendLine("\t<dict>")
			appendLine("\t\t<key>Hour</key>")
			appendLine("\t\t<integer>$runAtHour</integer>")
			appendLine("\t\t<key>Minute</key>")
			appendLine("\t\t<integer>$runAtMinute</integer>")
			appendLine("\t</dict>")
			appendLine("\t<key>RunAtLoad</key>")
			appendLine("\t<true/>")
			if (logFilePath != null) {
				appendLine("\t<key>StandardOutPath</key>")
				appendLine("\t<string>${logFilePath.escapeXml()}</string>")
				appendLine("\t<key>StandardErrorPath</key>")
				appendLine("\t<string>${logFilePath.escapeXml()}</string>")
			}
			appendLine("</dict>")
			append("</plist>")
		}

	/**
	 * Resolve the LaunchAgent plist path under [userHome].
	 *
	 * @return The `~/Library/LaunchAgents/<label>.plist` path.
	 */
	private fun plistPath(): Path =
		userHome / "Library" / "LaunchAgents" / "$LAUNCHD_LABEL.plist"

	/**
	 * Resolve the current user's numeric id for the `gui/<uid>` launchd domain target.
	 *
	 * @return The uid as reported by `id -u`.
	 */
	private fun currentUid(): String = execute("id", "-u").second.trim()

	/**
	 * Escape XML metacharacters for inclusion in plist element text.
	 *
	 * @return The string with `&`, `<`, and `>` replaced by their XML entities.
	 */
	private fun String.escapeXml(): String =
		replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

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
			error("launchctl command failed (exit $exitCode): ${args.joinToString(" ")}\n$output")
		}
	}

	companion object {
		/** Reverse-DNS launchd label, also used as the plist file name. */
		private const val LAUNCHD_LABEL = "cz.pizavo.omnisign.renewal"

		/** How `launchctl print-disabled` marks a service that is off, in older and in newer versions of macOS. */
		private val SWITCHED_OFF_MARKS = setOf("true", "disabled")

		/** The exit code of `launchctl bootout` while the run it stops is still ending (`EINPROGRESS`). */
		private const val STILL_ENDING = 36

		/** How long [unload] waits before it asks again whether launchd has let go of the agent, in milliseconds. */
		private const val UNLOAD_POLL_MILLIS = 200L

		/** What an [install] that fails adds when it leaves the agent, loaded before, unloaded. */
		private const val FORMER_JOB_NOT_LOADED =
			"The former job could not be loaded again either, so it does not run before you log in again."
	}
}
