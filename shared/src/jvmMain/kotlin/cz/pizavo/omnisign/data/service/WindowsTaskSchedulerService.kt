package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import kotlin.io.encoding.Base64

/**
 * [OsSchedulerService] implementation for Windows that manages a single daily task.
 *
 * **install** uses PowerShell's `Register-ScheduledTask` cmdlet because
 * `New-ScheduledTaskAction` keeps the executable apart from its arguments
 * (`-Execute` / `-Argument`), where `schtasks /create /tr` takes them as one command
 * line. The registration script reaches PowerShell through `-EncodedCommand`, Base64 of
 * its UTF-16LE bytes, rather than `-Command`: by default Java's [ProcessBuilder] leaves the
 * double quotes inside an argument unescaped on Windows, and PowerShell's command-line
 * parsing then strips them, so the quotes around the paths in the task's arguments would be
 * lost and a path with a space in it cut there. Encoding bypasses that parsing altogether.
 * PowerShell writes the errors of an encoded script as CLIXML, so the script writes the message of
 * its own error as plain text instead (see [buildRegisterScript]).
 *
 * The registered task sets `StartWhenAvailable`, so a daily run missed while the machine was
 * off or asleep is caught up once the machine is next available instead of being skipped
 * until the next day. It also sets `AllowStartIfOnBatteries` and `DontStopIfGoingOnBatteries`:
 * by default Task Scheduler neither starts a task while the computer runs on battery nor lets one
 * that started on mains power go on once it is unplugged, so on a laptop used unplugged both the
 * run and its catch-up would be skipped, and pulling the charger would stop a run part way.
 *
 * **status** and **uninstall** use the lightweight `schtasks` CLI instead
 * because their arguments are simple strings with no quoting ambiguity, and
 * `schtasks` starts significantly faster than PowerShell (no .NET runtime init).
 *
 * Registering a task replaces its settings too, among them the one that says whether it is switched
 * on. So unless the user asked for the task to be on, **install** first asks for its **status**, and
 * registers a task they switched off as one that is switched off.
 *
 * The task is identified by [taskName], which is [OsSchedulerService.JOB_TAG] unless the caller
 * names another; tests do, so that they never replace or remove a renewal task the user installed.
 * Each `install` call replaces any existing task with that name via `-Force`, making the operation
 * idempotent.
 *
 * @param startProcess Starts each command this service runs. The DI graph passes [ProcessBuilder.start].
 *   It has no default, so that no spec can start a real command by leaving it out.
 * @param taskName Name of the scheduled task this service registers, queries and removes.
 */
class WindowsTaskSchedulerService(
	private val startProcess: (ProcessBuilder) -> Process,
	private val taskName: String = OsSchedulerService.JOB_TAG,
) : OsSchedulerService {

	override fun install(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
		switchOn: Boolean,
	) {
		val staysOff = !switchOn && status() == SchedulerStatus.SWITCHED_OFF
		run(*buildInstallCommand(cliExecutablePath, runAtHour, runAtMinute, logFilePath, staysOff).toTypedArray())
	}

	/**
	 * Build the PowerShell invocation that [install] runs: the script of [buildRegisterScript] for
	 * the action of [buildAction], handed over through `-EncodedCommand` so that no quote in it is
	 * lost on the way (see the class description).
	 *
	 * @param switchedOff Whether the task is registered switched off.
	 * @return The program and its arguments, for [ProcessBuilder].
	 */
	internal fun buildInstallCommand(
		cliExecutablePath: String,
		runAtHour: Int,
		runAtMinute: Int,
		logFilePath: String?,
		switchedOff: Boolean,
	): List<String> {
		val (exe, args) = buildAction(cliExecutablePath, logFilePath)
		val script = buildRegisterScript(exe, args, clockTime(runAtHour, runAtMinute), switchedOff)
		val encoded = Base64.Default.encode(script.toByteArray(Charsets.UTF_16LE))
		return listOf("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
	}

	/**
	 * Build the PowerShell command that registers (or replaces) the daily task.
	 *
	 * The task settings enable `StartWhenAvailable`, so a run missed because the machine was
	 * off or asleep at [startTime] is executed as soon as the machine is next available rather
	 * than skipped until the following day. Task Scheduler coalesces multiple missed
	 * occurrences into a single catch-up run. They also let the task start while the computer
	 * runs on battery, and keep running when it is unplugged, which Task Scheduler's defaults
	 * forbid. With [switchedOff] they switch the task off, as *Disable* in Task Scheduler does.
	 *
	 * The script turns PowerShell's progress records off, stops at its first error, and writes that
	 * error's message to standard output, encoded as UTF-8, before it exits with 1, so that
	 * [install] reports the message as PowerShell gave it. Left to PowerShell, the error would reach
	 * standard error as CLIXML, the form in which PowerShell writes the errors of a script handed
	 * over through `-EncodedCommand`.
	 *
	 * @param exe Executable to launch (the OmniSign binary, or `cmd` when redirecting output).
	 * @param args Arguments passed to [exe].
	 * @param startTime Daily trigger time in `HH:mm` form.
	 * @param switchedOff Whether the task is registered switched off.
	 * @return The PowerShell script that [buildInstallCommand] encodes.
	 */
	internal fun buildRegisterScript(exe: String, args: String, startTime: String, switchedOff: Boolean): String =
		buildString {
			append("\$ProgressPreference = 'SilentlyContinue'; \$ErrorActionPreference = 'Stop'; try { ")
			append("\$action = New-ScheduledTaskAction")
			append(" -Execute '${exe.escapeSingleQuote()}'")
			append(" -Argument '${args.escapeSingleQuote()}'")
			append("; \$trigger = New-ScheduledTaskTrigger -Daily -At '${startTime}'")
			append("; \$settings = New-ScheduledTaskSettingsSet -StartWhenAvailable")
			append(" -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries")
			if (switchedOff) append(" -Disable")
			append("; Register-ScheduledTask")
			append(" -TaskName '${taskName.escapeSingleQuote()}'")
			append(" -Action \$action -Trigger \$trigger -Settings \$settings -Force | Out-Null")
			append(" } catch { \$bytes = [Text.Encoding]::UTF8.GetBytes(\$_.Exception.Message)")
			append("; \$out = [Console]::OpenStandardOutput(); \$out.Write(\$bytes, 0, \$bytes.Length); \$out.Flush()")
			append("; exit 1 }")
		}

	override fun uninstall() {
		execute("schtasks", "/delete", "/tn", taskName, "/f")
	}

	/**
	 * Whether Task Scheduler has the task, for which `schtasks /query` succeeds, and whether the task's
	 * definition says that it is switched off (see [isSwitchedOff]). The definition is asked for as XML, which
	 * reads the same in every language of Windows.
	 */
	override fun status(): SchedulerStatus {
		val (exitCode, definition) = execute("schtasks", "/query", "/tn", taskName, "/xml")
		return when {
			exitCode != 0 -> SchedulerStatus.NOT_INSTALLED
			isSwitchedOff(definition) -> SchedulerStatus.SWITCHED_OFF
			else -> SchedulerStatus.INSTALLED
		}
	}

	/**
	 * Whether [definition], a task as `schtasks /query /xml` writes it, describes one that never starts because
	 * it is switched off: the task itself is, as *Disable* in Task Scheduler does it, or no trigger of it is on.
	 * Each says so with an `Enabled` element of its own.
	 *
	 * The definition names UTF-16 as its encoding but arrives in the code page of the console, where an XML
	 * parser would trip. So only its tags are looked for, which are ASCII, and which the text between them,
	 * where each `<` is escaped, cannot hold.
	 *
	 * @param definition What `schtasks` wrote.
	 * @return `true` when the task is switched off, and `false` also when the definition does not say.
	 */
	internal fun isSwitchedOff(definition: String): Boolean {
		val settings = definition.substringAfter("<Settings>", "").substringBefore("</Settings>")
		if (SWITCHED_OFF in settings) return true
		val triggers = TRIGGERS.find(definition)?.value ?: return false
		return TRIGGER.findAll(triggers).all { SWITCHED_OFF in it.value }
	}

	/**
	 * Build the scheduled task action pair (executable, arguments).
	 *
	 * When a [logFilePath] is provided, the action delegates to `cmd` so that
	 * shell-level output redirection (`>>`) works. The executable and the log file are
	 * quoted, so either may contain spaces, and the whole command line is wrapped in one
	 * more pair of quotes and run with `/s`, under which `cmd` strips exactly that outer
	 * pair. Without it, `cmd /c` given more than two quotes strips the first and the last
	 * of them, the opening quote of the executable's path and the closing quote of the log
	 * file's. Otherwise the OmniSign executable is invoked directly, its path in a field of
	 * its own.
	 *
	 * @return A pair of (executable, arguments) for `New-ScheduledTaskAction`.
	 */
	internal fun buildAction(cliExecutablePath: String, logFilePath: String?): Pair<String, String> =
		if (logFilePath != null) {
			"cmd" to "/s /c \"\"$cliExecutablePath\" renew >> \"$logFilePath\" 2>&1\""
		} else {
			cliExecutablePath to "renew"
		}

	/**
	 * Run the command [args] to its end, and throw an [IllegalStateException] with its exit code and output when
	 * it fails.
	 */
	private fun run(vararg args: String) {
		val (exitCode, output) = execute(*args)
		if (exitCode != 0) {
			error("Scheduler command failed (exit $exitCode): $output")
		}
	}

	/**
	 * Run the command [args] to its end, whatever its exit code.
	 *
	 * @return Its exit code, and what it wrote to standard output and standard error, read as UTF-8, which
	 *   leaves the ASCII in the output of a program that writes in another code page as it is.
	 */
	private fun execute(vararg args: String): Pair<Int, String> {
		val process = startProcess(ProcessBuilder(*args).redirectErrorStream(true))
		val output = process.inputStream.bufferedReader().readText()
		return process.waitFor() to output
	}

	/**
	 * This string with each character PowerShell takes for a single quote doubled, which a
	 * single-quoted PowerShell string reads back as the one character. PowerShell ends such a
	 * string at the apostrophe and at the typographic quotes U+2018 to U+201B alike, so a path with
	 * a typographic apostrophe, as in a name like O’Brien, would otherwise end the string early and
	 * break the parse of the script, which then fails before it can catch any error.
	 */
	private fun String.escapeSingleQuote(): String = buildString {
		for (char in this@escapeSingleQuote) {
			if (char in POWERSHELL_SINGLE_QUOTES) append(char)
			append(char)
		}
	}

	companion object {
		/** How a task's definition says that the task, or a trigger of it, is switched off. */
		private const val SWITCHED_OFF = "<Enabled>false</Enabled>"

		/** All triggers in a task's definition, in an element that is empty when the task has none. */
		private val TRIGGERS = Regex("<Triggers\\s*/>|<Triggers>.*?</Triggers>", RegexOption.DOT_MATCHES_ALL)

		/** One of these triggers, such as a `CalendarTrigger`. */
		private val TRIGGER = Regex("<(\\w+Trigger)\\b[^>]*(?:/>|>.*?</\\1>)", RegexOption.DOT_MATCHES_ALL)

		/** The characters PowerShell ends a single-quoted string at: the apostrophe and U+2018 to U+201B. */
		private const val POWERSHELL_SINGLE_QUOTES = "'\u2018\u2019\u201A\u201B"
	}
}
