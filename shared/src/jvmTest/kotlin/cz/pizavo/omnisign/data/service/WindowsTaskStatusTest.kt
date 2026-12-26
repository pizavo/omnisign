package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlin.io.encoding.Base64

/**
 * Verifies how [WindowsTaskSchedulerService] reads from the definition of the task whether the user switched it
 * off, and that installing the job again leaves such a task switched off unless the user asked for it to be on.
 *
 * The service gets [FakeCommands] for the commands it runs, so no test starts a process or reaches Task Scheduler,
 * and all of them run on every platform.
 */
class WindowsTaskStatusTest : FunSpec({

	val exe = "C:\\omnisign\\omnisign.exe"
	val query = "schtasks /query /tn omnisign-test /xml"
	val dailyTrigger = "<CalendarTrigger>\r\n<StartBoundary>2026-12-26T02:00:00</StartBoundary>\r\n" +
		"<ScheduleByDay>\r\n<DaysInterval>1</DaysInterval>\r\n</ScheduleByDay>\r\n</CalendarTrigger>"
	val dailyTriggerOff = dailyTrigger.replace("</StartBoundary>", "</StartBoundary>\r\n<Enabled>false</Enabled>")

	/** The definition of a task with [triggers] and [flags] among its settings, run from the folder [folder]. */
	fun definition(
		triggers: String = "<Triggers>\r\n$dailyTrigger\r\n</Triggers>",
		flags: String = "",
		folder: String = "C:\\omnisign",
	): String =
		"""
		<?xml version="1.0" encoding="UTF-16"?>
		<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
		<RegistrationInfo>
		<URI>\omnisign-test</URI>
		</RegistrationInfo>
		<Settings>
		<DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
		<StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
		$flags
		<StartWhenAvailable>true</StartWhenAvailable>
		<IdleSettings>
		<StopOnIdleEnd>true</StopOnIdleEnd>
		</IdleSettings>
		</Settings>
		$triggers
		<Actions Context="Author">
		<Exec>
		<Command>$folder\omnisign.exe</Command>
		<Arguments>renew</Arguments>
		</Exec>
		</Actions>
		</Task>
		""".trimIndent().lines().joinToString("\r\n")

	val switchedOff = definition(flags = "<Enabled>false</Enabled>")

	/** A service that works on the task `omnisign-test` and runs [commands]. */
	fun serviceWith(commands: FakeCommands) = WindowsTaskSchedulerService(commands, taskName = "omnisign-test")

	val service = serviceWith(FakeCommands())

	/** The registration script that the PowerShell command line [call] hands over. */
	fun scriptOf(call: String): String =
		Base64.Default.decode(call.substringAfterLast(' ')).toString(Charsets.UTF_16LE)

	test("status asks for the task's definition and tells a task that is missing, on and switched off apart") {
		val commands = FakeCommands()
		val scheduler = serviceWith(commands)

		commands.answers[query] = 1 to "ERROR: The system cannot find the file specified.\r\n"
		scheduler.status() shouldBe SchedulerStatus.NOT_INSTALLED
		commands.answers[query] = 0 to definition()
		scheduler.status() shouldBe SchedulerStatus.INSTALLED
		commands.answers[query] = 0 to switchedOff
		scheduler.status() shouldBe SchedulerStatus.SWITCHED_OFF

		commands.calls shouldContainExactly List(3) { query }
	}

	test("a task is not switched off while it is on or a trigger of it is") {
		listOf(
			definition(),
			definition(flags = "<Enabled>true</Enabled>"),
			definition(triggers = "<Triggers>\r\n$dailyTriggerOff\r\n$dailyTrigger\r\n</Triggers>"),
			definition(triggers = "<Triggers>\r\n$dailyTrigger\r\n$dailyTriggerOff\r\n</Triggers>"),
			definition(triggers = "<Triggers>\r\n<LogonTrigger />\r\n$dailyTriggerOff\r\n</Triggers>"),
		).forEach { withClue(it) { service.isSwitchedOff(it).shouldBeFalse() } }
	}

	test("a task none of whose triggers is on never starts, so it counts as switched off") {
		listOf(
			"<Triggers>\r\n$dailyTriggerOff\r\n</Triggers>",
			"<Triggers>\r\n$dailyTriggerOff\r\n$dailyTriggerOff\r\n</Triggers>",
			"<Triggers />",
			"<Triggers>\r\n</Triggers>",
		).forEach { withClue(it) { service.isSwitchedOff(definition(triggers = it)).shouldBeTrue() } }
	}

	test("letters outside ASCII, which arrive in the code page of the console, do not hide that a task is off") {
		val folder = "C:\\Users\\Ji\uFFFD\uFFFD"

		service.isSwitchedOff(definition(folder = folder)).shouldBeFalse()
		service.isSwitchedOff(definition(flags = "<Enabled>false</Enabled>", folder = folder)).shouldBeTrue()
	}

	test("a definition that says nothing of settings or triggers leaves the task installed") {
		listOf("", "omnisign-test\r\n", "<Enabled>false</Enabled>").forEach {
			withClue(it) { service.isSwitchedOff(it).shouldBeFalse() }
		}
	}

	test("install registers a task that is switched off with its new program and leaves it switched off") {
		val commands = FakeCommands().apply { answers[query] = 0 to switchedOff }

		serviceWith(commands).install(exe, 3, 30, null, switchOn = false)

		commands.calls.size shouldBe 2
		commands.calls.first() shouldBe query
		val script = scriptOf(commands.calls.last())
		script shouldContain "-Execute '$exe'"
		script shouldContain "-Daily -At '03:30'"
		script shouldContain " -Disable; Register-ScheduledTask"
	}

	test("install registers a task that is on, or that is not there yet, switched on") {
		listOf(0 to definition(), 1 to "ERROR: The system cannot find the file specified.\r\n").forEach { answer ->
			val commands = FakeCommands().apply { answers[query] = answer }

			serviceWith(commands).install(exe, 2, 0, null, switchOn = false)

			scriptOf(commands.calls.last()) shouldNotContain "-Disable"
		}
	}

	test("install switches a task on when the user asks for it, and has nothing to ask Task Scheduler then") {
		val commands = FakeCommands().apply { answers[query] = 0 to switchedOff }

		serviceWith(commands).install(exe, 2, 0, null, switchOn = true)

		commands.calls.single() shouldStartWith "powershell "
		scriptOf(commands.calls.single()) shouldNotContain "-Disable"
	}

	test("install fails with what PowerShell wrote when it refuses the task") {
		val refused = service.buildInstallCommand(exe, 2, 0, null, switchedOff = false).joinToString(" ")
		val commands = FakeCommands().apply { answers[refused] = 1 to "Access is denied." }

		shouldThrow<IllegalStateException> { serviceWith(commands).install(exe, 2, 0, null, switchOn = true) }
			.message shouldBe "Scheduler command failed (exit 1): Access is denied."
	}

	test("uninstall deletes the task whether it is on or switched off, and takes a refusal without an error") {
		val delete = "schtasks /delete /tn omnisign-test /f"
		val commands = FakeCommands().apply { answers[delete] = 1 to "ERROR: Access is denied.\r\n" }

		serviceWith(commands).uninstall()

		commands.calls shouldContainExactly listOf(delete)
	}
})
