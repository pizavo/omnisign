package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies the timer that [SystemdSchedulerService] registers, how it tells whether the job is installed, that an
 * install that fails leaves the job as it was before, and that an uninstall fails, deleting nothing, only where
 * systemd says that the timer still runs, or cannot be asked while logind says that the account's service manager
 * does.
 *
 * Every service here gets [FakeCommands] for the commands it runs and a temporary home folder, so no test starts a
 * process or touches the user's units, and all of them run on every platform. The tests of a job the user switched
 * off are in [SystemdSwitchedOffTest], and those that run a stand-in for
 * `systemctl` as a process are in [SystemdSchedulerServiceTest].
 */
class SystemdTimerTest : FunSpec({

	val exe = "/opt/omnisign/bin/omnisign"
	val showTimer = "systemctl --user show omnisign-renewal.timer --property=LoadState --property=UnitFileState"
	val showActive = "systemctl --user show omnisign-renewal.timer --property=ActiveState"
	val probe = "systemctl --user show-environment"
	val daemonReload = "systemctl --user daemon-reload"
	val enableTimer = "systemctl --user enable omnisign-renewal.timer"
	val startTimer = "systemctl --user start omnisign-renewal.timer"
	val stopTimer = "systemctl --user stop omnisign-renewal.timer"
	val disableTimer = "systemctl --user disable omnisign-renewal.timer"
	val disableTimerNow = "systemctl --user disable --now omnisign-renewal.timer"
	val showAccount = "loginctl show-user jan --property=State"
	val noBus = 1 to "Failed to connect to bus: No medium found\n"

	/** The answer of `systemctl show` for a timer whose unit is in [loadState] and whose file is in [unitFileState]. */
	fun answer(loadState: String, unitFileState: String) = 0 to "LoadState=$loadState\nUnitFileState=$unitFileState\n"

	/** The service unit under [home]. */
	fun serviceUnit(home: Path): Path = home / ".config" / "systemd" / "user" / "omnisign-renewal.service"

	/** The timer unit under [home]. */
	fun timerUnit(home: Path): Path = home / ".config" / "systemd" / "user" / "omnisign-renewal.timer"

	/** A home folder that holds the units of a job set up before. */
	fun homeWithJob(): Path = tempdir().toPath().also { home ->
		serviceUnit(home).apply { parent.createDirectories() }.writeText("former service")
		timerUnit(home).writeText("former timer")
	}

	/** A service of the account `jan` working under [home] that runs [commands]. */
	fun serviceIn(home: Path, commands: FakeCommands) =
		SystemdSchedulerService(commands, userHome = home, userName = "jan")

	/** Commands of a shell that cannot reach the account's service manager, which answers no `systemctl --user`. */
	fun commandsWithoutBus() = FakeCommands().apply {
		listOf(stopTimer, disableTimer, showActive, daemonReload).forEach { answers[it] = noBus }
	}

	val service = serviceIn(tempdir().toPath(), FakeCommands())

	test("the timer and the crontab line's text give the time in ASCII digits whatever the regional format") {
		withArabicDigits { service.renderTimerUnit(3, 5) } shouldContain "\nOnCalendar=*-*-* 03:05:00\n"
		withArabicDigits { service.noSystemdMessage("/usr/bin/omnisign", 13, 30, null) } shouldContain
			"runs daily at 13:30:\n"
	}

	test("the job is installed in each state systemctl is-enabled counts as enabled, once its timer is loaded") {
		listOf("enabled", "enabled-runtime", "static", "alias", "indirect", "generated").forEach { state ->
			withClue(state) {
				service.timerStatus(0, answer("loaded", state).second) shouldBe SchedulerStatus.INSTALLED
			}
		}
		service.timerStatus(0, "UnitFileState=enabled\r\nLoadState=loaded\r\n") shouldBe SchedulerStatus.INSTALLED
	}

	test("the job is not installed when systemd refuses its timer or finds none, though the file counts as enabled") {
		listOf("bad-setting", "not-found", "error", "masked").forEach { state ->
			withClue(state) {
				service.timerStatus(0, answer(state, "enabled").second) shouldBe SchedulerStatus.NOT_INSTALLED
			}
		}
		service.timerStatus(0, "LoadState=not-found\n") shouldBe SchedulerStatus.NOT_INSTALLED
	}

	test("nothing is known of the timer when systemctl fails or leaves a state out") {
		service.timerStatus(1, answer("loaded", "disabled").second).shouldBeNull()
		service.timerStatus(0, "").shouldBeNull()
		service.timerStatus(0, "UnitFileState=disabled\n").shouldBeNull()
		service.timerStatus(0, "LoadState=loaded\nUnitFileState=\n").shouldBeNull()
		service.timerStatus(0, "LoadState=loaded\n").shouldBeNull()
	}

	test("a job without the timer's unit file is not installed, and systemd is asked nothing then") {
		val commands = FakeCommands()

		serviceIn(tempdir().toPath(), commands).status() shouldBe SchedulerStatus.NOT_INSTALLED

		commands.calls.shouldBeEmpty()
	}

	test("status asks systemd about a timer whose unit file exists") {
		val commands = FakeCommands()
		val systemd = serviceIn(homeWithJob(), commands)

		commands.answers[showTimer] = answer("loaded", "enabled")
		systemd.status() shouldBe SchedulerStatus.INSTALLED
		commands.answers[showTimer] = answer("bad-setting", "enabled")
		systemd.status() shouldBe SchedulerStatus.NOT_INSTALLED

		commands.calls shouldContainExactly listOf(showTimer, showTimer)
	}

	test("status goes by the unit file where systemd cannot tell, as without a user session") {
		val commands = FakeCommands()
		val systemd = serviceIn(homeWithJob(), commands)

		commands.answers[showTimer] = 1 to "Failed to connect to bus: No medium found\n"
		systemd.status() shouldBe SchedulerStatus.INSTALLED
		commands.missing += "systemctl"
		systemd.status() shouldBe SchedulerStatus.INSTALLED
	}

	test("install writes both units, has systemd read them, and enables and starts the timer in separate steps") {
		val home = tempdir().toPath()
		val commands = FakeCommands()

		serviceIn(home, commands).install(exe, 3, 30, null, switchOn = false)

		serviceUnit(home).readText() shouldContain "ExecStart=\"$exe\" renew"
		timerUnit(home).readText() shouldContain "OnCalendar=*-*-* 03:30:00"
		commands.calls shouldContainExactly
			listOf(probe, daemonReload, enableTimer, startTimer)
	}

	test("install without a systemd user instance writes no unit and asks systemd nothing more") {
		val home = tempdir().toPath()
		val failing = FakeCommands().apply { answers[probe] = 1 to "Failed to connect to bus: No medium found\n" }
		val absent = FakeCommands().apply { missing += "systemctl" }

		listOf(failing, absent).forEach { commands ->
			val systemd = serviceIn(home, commands)
			systemd.isAvailable().shouldBeFalse()
			shouldThrow<IllegalStateException> { systemd.install(exe, 2, 0, null, switchOn = false) }
				.message shouldContain "requires systemd"
			commands.calls shouldContainExactly listOf(probe, probe)
		}
		home.listDirectoryEntries().shouldBeEmpty()
		service.isAvailable().shouldBeTrue()
	}

	test("uninstall stops the timer, turns it off and removes both units, whether there is a systemctl or not") {
		val installed = FakeCommands().apply { answers[showActive] = 0 to "ActiveState=inactive\n" }
		val absent = FakeCommands().apply { missing += "systemctl" }
		listOf(installed, absent).forEach { commands ->
			val home = homeWithJob()

			serviceIn(home, commands).uninstall()

			commands.calls shouldContainExactly listOf(stopTimer, disableTimer, showActive, daemonReload)
			timerUnit(home).parent.listDirectoryEntries().shouldBeEmpty()
		}
	}

	test("uninstall stops a timer that systemd cannot disable, as when its unit file is already gone") {
		val commands = FakeCommands()
		commands.answers[showActive] = 0 to "ActiveState=active\n"
		listOf(disableTimer, disableTimerNow).forEach { call ->
			commands.answers[call] = 1 to "Failed to disable unit: Unit omnisign-renewal.timer does not exist\n"
		}
		val systemd = SystemdSchedulerService(
			startProcess = { builder ->
				if (builder.command().joinToString(" ") == stopTimer) {
					commands.answers[showActive] = 0 to "ActiveState=inactive\n"
				}
				commands(builder)
			},
			userHome = tempdir().toPath(),
			userName = "jan",
		)

		systemd.uninstall()

		commands.calls shouldContainExactly listOf(stopTimer, disableTimer, showActive, daemonReload)
	}

	test("uninstall fails and leaves both units when systemd still runs the timer afterwards") {
		val home = homeWithJob()
		val commands = FakeCommands()
		commands.answers[stopTimer] = 1 to "Failed to stop omnisign-renewal.timer: Access denied\n"
		commands.answers[showActive] = 0 to "ActiveState=active\n"

		val error = shouldThrow<IllegalStateException> { serviceIn(home, commands).uninstall() }

		error.message shouldContain "systemd still runs its timer"
		error.message shouldContain stopTimer
		commands.calls shouldContainExactly listOf(stopTimer, disableTimer, showActive)
		serviceUnit(home).readText() shouldBe "former service"
		timerUnit(home).readText() shouldBe "former timer"
	}

	test("uninstall fails and leaves both units where systemd cannot be asked but runs the account's services") {
		val home = homeWithJob()
		val commands = commandsWithoutBus().apply { answers[showAccount] = 0 to "State=lingering\n" }

		val error = shouldThrow<IllegalStateException> { serviceIn(home, commands).uninstall() }

		error.message shouldContain "cannot be reached from here, so it may still run the timer"
		error.message shouldContain "in a login session of the account's own"
		error.message shouldContain "`XDG_RUNTIME_DIR=/run/user/$(id -u)`"
		commands.calls shouldContainExactly listOf(stopTimer, disableTimer, showActive, showAccount)
		serviceUnit(home).readText() shouldBe "former service"
		timerUnit(home).readText() shouldBe "former timer"
	}

	test("uninstall removes both units where systemd cannot be asked and runs nothing for the account") {
		val unknown = commandsWithoutBus().apply {
			answers[showAccount] = 1 to "Failed to get user: User ID 1000 is not logged in or lingering\n"
		}
		val withoutLogind = commandsWithoutBus().apply { missing += "loginctl" }
		listOf(unknown, withoutLogind).forEach { commands ->
			val home = homeWithJob()

			serviceIn(home, commands).uninstall()

			commands.calls shouldContainExactly
				listOf(stopTimer, disableTimer, showActive, showAccount, daemonReload)
			timerUnit(home).parent.listDirectoryEntries().shouldBeEmpty()
		}
	}

	test("the timer is active or not as systemctl says, and nothing is known when it fails or does not say") {
		service.timerActive(0, "ActiveState=active\n") shouldBe true
		service.timerActive(0, "ActiveState=active\r\n") shouldBe true
		listOf("inactive", "failed", "deactivating").forEach { state ->
			withClue(state) { service.timerActive(0, "ActiveState=$state\n") shouldBe false }
		}
		service.timerActive(1, "ActiveState=active\n").shouldBeNull()
		service.timerActive(0, "ActiveState=\n").shouldBeNull()
		service.timerActive(0, "").shouldBeNull()
	}

	test("a new job whose install fails at any step leaves no unit behind and its timer disabled") {
		listOf(daemonReload, enableTimer, startTimer).forEach { failing ->
			withClue(failing) {
				val home = tempdir().toPath()
				val commands = FakeCommands()
				commands.answers[failing] = 1 to "Unit omnisign-renewal.timer has a bad unit file setting.\n"
				val systemd = serviceIn(home, commands)

				val error = shouldThrow<IllegalStateException> { systemd.install(exe, 2, 0, null, switchOn = false) }

				error.message shouldContain "has a bad unit file setting"
				timerUnit(home).parent.listDirectoryEntries().shouldBeEmpty()
				systemd.status() shouldBe SchedulerStatus.NOT_INSTALLED
				commands.calls.takeLast(2) shouldContainExactly listOf(disableTimerNow, daemonReload)
			}
		}
	}

	test("an installed job whose install fails gets its units back before systemd reads them, and its timer on again") {
		val home = homeWithJob()
		val timersRead = mutableListOf<String>()
		val commands = FakeCommands { call -> if (call == daemonReload) timersRead += timerUnit(home).readText() }
		commands.answers[showTimer] = answer("loaded", "enabled")
		commands.answers[startTimer] = 1 to "Job failed.\n"
		val systemd = serviceIn(home, commands)

		shouldThrow<IllegalStateException> {
			systemd.install(exe, 2, 0, null, switchOn = false)
		}.message shouldContain "Job failed."

		serviceUnit(home).readText() shouldBe "former service"
		timerUnit(home).readText() shouldBe "former timer"
		timersRead.last() shouldBe "former timer"
		commands.calls shouldContainExactly listOf(
			probe, showTimer,
			daemonReload, enableTimer, startTimer,
			daemonReload, enableTimer, startTimer,
		)
		systemd.status() shouldBe SchedulerStatus.INSTALLED
	}

	test("an installed job gets the unit already replaced back when the other one cannot be written") {
		val home = homeWithJob()
		val commands = FakeCommands { call ->
			if (call == showTimer) {
				timerUnit(home).deleteExisting()
				(timerUnit(home).createDirectory() / "in-the-way").writeText("")
			}
		}
		commands.answers[showTimer] = answer("loaded", "enabled")

		val error = shouldThrow<IOException> { serviceIn(home, commands).install(exe, 2, 0, null, switchOn = false) }

		serviceUnit(home).readText() shouldBe "former service"
		error.suppressed.toList() shouldHaveSize 1
		commands.calls shouldContainExactly listOf(probe, showTimer)
	}

	test("a job the user had disabled gets its units back and stays disabled when switching it on fails") {
		val home = homeWithJob()
		val commands = FakeCommands()
		commands.answers[showTimer] = answer("loaded", "disabled")
		commands.answers[enableTimer] = 1 to "Access denied\n"

		shouldThrow<IllegalStateException> { serviceIn(home, commands).install(exe, 2, 0, null, switchOn = true) }

		serviceUnit(home).readText() shouldBe "former service"
		timerUnit(home).readText() shouldBe "former timer"
		commands.calls.takeLast(3) shouldContainExactly listOf(enableTimer, disableTimerNow, daemonReload)
	}

	test("install says why it failed even when the units cannot be put back") {
		val home = tempdir().toPath()
		val commands = FakeCommands { call ->
			if (call == startTimer) {
				timerUnit(home).deleteExisting()
				(timerUnit(home).createDirectory() / "in-the-way").writeText("")
			}
		}
		commands.answers[startTimer] = 1 to "Job failed.\n"

		val error = shouldThrow<IllegalStateException> {
			serviceIn(home, commands).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldContain "Job failed."
		error.suppressed.toList() shouldHaveSize 1
		timerUnit(home).exists().shouldBeTrue()
	}
})
