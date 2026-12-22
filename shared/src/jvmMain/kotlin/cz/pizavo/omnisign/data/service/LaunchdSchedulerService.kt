package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.replaceFileContents
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readBytes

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
 * run `RunAtLoad` starts at once then takes it up. An [install] that fails puts the former property
 * list back, or leaves none where there was none, as launchd would load the new one at the next login
 * though the install was reported as failed.
 *
 * @param startProcess Starts each command this service runs. The DI graph passes [ProcessBuilder.start].
 *   It has no default, so that no spec can start a real command by leaving it out.
 * @param userHome Home folder whose `Library/LaunchAgents` holds the property list, the current user's
 *   unless the caller names another; tests do, so that they never touch the user's agents.
 */
class LaunchdSchedulerService(
	private val startProcess: (ProcessBuilder) -> Process,
	private val userHome: Path = Path(System.getProperty("user.home")),
) : OsSchedulerService {

	override fun install(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
	) {
		val plist = plistPath()
		val contents = renderPlist(cliExecutablePath, runAtHour, runAtMinute, logFilePath).encodeToByteArray()
		val formerContents = if (plist.exists()) plist.readBytes() else null
		val domain = "gui/${currentUid()}"
		val wasLoaded = isLoaded(domain)
		if (wasLoaded && contents.contentEquals(formerContents)) return
		try {
			replaceFileContents(plist, contents)
			runQuietly("launchctl", "bootout", "$domain/$LAUNCHD_LABEL")
			run("launchctl", "bootstrap", domain, plist.toString())
		} catch (e: Exception) {
			try {
				restore(formerContents, if (wasLoaded) domain else null)
			} catch (failure: IOException) {
				e.addSuppressed(failure)
			}
			throw e
		}
	}

	/**
	 * Put the property list back as it was before an [install] that failed part way, or delete it where
	 * there was none, and load the agent again where it was loaded.
	 *
	 * @param formerContents What the property list held before, or `null` when there was none.
	 * @param domain The launchd domain the agent was loaded in, or `null` when it was not loaded.
	 * @throws IOException When the property list cannot be put back.
	 */
	private fun restore(formerContents: ByteArray?, domain: String?) {
		val plist = plistPath()
		if (formerContents == null) plist.deleteIfExists() else replaceFileContents(plist, formerContents)
		if (domain != null) runQuietly("launchctl", "bootstrap", domain, plist.toString())
	}

	override fun uninstall() {
		runQuietly("launchctl", "bootout", "gui/${currentUid()}/$LAUNCHD_LABEL")
		plistPath().deleteIfExists()
	}

	/**
	 * Whether the agent's property list exists, which launchd loads at every login, so the job counts as
	 * installed also while the agent is not loaded.
	 */
	override fun isInstalled(): Boolean =
		plistPath().exists()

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

	/**
	 * Run a best-effort command, logging and swallowing any failure.
	 *
	 * Used to remove a previously loaded agent before re-bootstrapping, where a missing agent
	 * is an expected and ignorable outcome, and to load the former agent again after an [install] that
	 * failed, which must not hide why it did.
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

	companion object {
		/** Reverse-DNS launchd label, also used as the plist file name. */
		private const val LAUNCHD_LABEL = "cz.pizavo.omnisign.renewal"
	}
}
