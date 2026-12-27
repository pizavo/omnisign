package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.io.encoding.Base64

/**
 * Verifies the registration script, the task's action and the PowerShell command line that
 * [WindowsTaskSchedulerService] builds: the settings the task is registered with, the quoting of
 * every value the script holds, and the encoding that keeps the quotes on the way to PowerShell.
 *
 * Building them registers nothing and starts no process, so these tests run on every platform. The
 * tests that reach Task Scheduler, or start the action's command line, are in
 * [WindowsTaskSchedulerServiceTest].
 */
class WindowsTaskScriptTest : FunSpec({

	val service = WindowsTaskSchedulerService(FakeCommands(), taskName = "omnisign-test")
	val spacedExe = "C:\\Users\\Jan Novak\\AppData\\Local\\omnisign-cli\\omnisign.exe"
	val spacedLog = "C:\\Users\\Jan Novak\\renewal logs\\renew.log"

	/** The script in [command], decoded from the argument after `-EncodedCommand`. */
	fun scriptOf(command: List<String>): String = Base64.Default.decode(command.last()).toString(Charsets.UTF_16LE)

	test("buildRegisterScript enables StartWhenAvailable for missed-run catch-up") {
		val script = service.buildRegisterScript("C:\\omnisign\\omnisign.exe", "renew", "02:00", switchedOff = false)
		script shouldContain "New-ScheduledTaskSettingsSet -StartWhenAvailable"
		script shouldContain "-Settings \$settings"
		script shouldContain "New-ScheduledTaskTrigger -Daily -At '02:00'"
	}

	test("buildRegisterScript lets the task start on battery power and keep running when the power is unplugged") {
		val script = service.buildRegisterScript("C:\\omnisign\\omnisign.exe", "renew", "02:00", switchedOff = false)
		script shouldContain "; \$settings = New-ScheduledTaskSettingsSet -StartWhenAvailable " +
			"-AllowStartIfOnBatteries -DontStopIfGoingOnBatteries; "
	}

	test("buildRegisterScript registers the renewal job's task name by default") {
		val script = WindowsTaskSchedulerService(FakeCommands())
			.buildRegisterScript("C:\\omnisign\\omnisign.exe", "renew", "02:00", switchedOff = false)
		script shouldContain "-TaskName '${OsSchedulerService.JOB_TAG}'"
	}

	test("buildRegisterScript quotes the task name it was given") {
		val script = WindowsTaskSchedulerService(FakeCommands(), taskName = "it's a test")
			.buildRegisterScript("C:\\omnisign\\omnisign.exe", "renew", "02:00", switchedOff = false)
		script shouldContain "-TaskName 'it''s a test'"
	}

	test("buildRegisterScript doubles a single quote in the executable and its arguments") {
		val script = service.buildRegisterScript(
			"C:\\Users\\O'Brien\\omnisign.exe", "renew >> 'log'", "02:00", switchedOff = false,
		)
		script shouldContain "-Execute 'C:\\Users\\O''Brien\\omnisign.exe'"
		script shouldContain "-Argument 'renew >> ''log'''"
	}

	test("buildRegisterScript doubles every character PowerShell takes for a single quote") {
		val script = service.buildRegisterScript(
			"C:\\Users\\O\u2019Brien\\omnisign.exe", "a\u2018b\u201Ac\u201Bd'e", "02:00", switchedOff = false,
		)
		script shouldContain "-Execute 'C:\\Users\\O\u2019\u2019Brien\\omnisign.exe'"
		script shouldContain "-Argument 'a\u2018\u2018b\u201A\u201Ac\u201B\u201Bd''e'"
	}

	test("buildRegisterScript writes an error's message as UTF-8, so that letters outside ASCII arrive intact") {
		val script = service.buildRegisterScript("C:\\omnisign\\omnisign.exe", "renew", "02:00", switchedOff = false)
		script shouldContain "[Text.Encoding]::UTF8.GetBytes(\$_.Exception.Message)"
	}

	test("buildAction runs the executable directly when there is no log file") {
		service.buildAction(spacedExe, null) shouldBe (spacedExe to "renew")
	}

	test("buildAction quotes both paths inside one outer pair of quotes that cmd strips") {
		service.buildAction(spacedExe, spacedLog) shouldBe
			("cmd" to "/s /c \"\"$spacedExe\" renew >> \"$spacedLog\" 2>&1\"")
	}

	test("buildInstallCommand hands the registration script to PowerShell encoded, quotes included") {
		val command = service.buildInstallCommand(spacedExe, 2, 5, spacedLog, switchedOff = false)

		command.take(4) shouldContainExactly listOf("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand")
		command.size shouldBe 5
		val script = scriptOf(command)
		val (exe, args) = service.buildAction(spacedExe, spacedLog)
		script shouldBe service.buildRegisterScript(exe, args, "02:05", switchedOff = false)
		script shouldContain "-Argument '/s /c \"\"$spacedExe\" renew >> \"$spacedLog\" 2>&1\"'"
	}

	test("buildInstallCommand gives the time in ASCII digits whatever the regional format") {
		val command = withArabicDigits { service.buildInstallCommand(spacedExe, 2, 5, null, switchedOff = false) }

		scriptOf(command) shouldContain "New-ScheduledTaskTrigger -Daily -At '02:05';"
	}
})
