package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly

/**
 * Verifies how [SystemdSchedulerService] reads the answer `loginctl show-user` gives about lingering,
 * which decides whether the CLI and the desktop app warn that the renewal timer stops while the
 * user is logged out, and that the schedulers without such a setting never ask for it.
 *
 * No test here starts a process, so all of them run on every platform. The tests that run a stand-in for
 * `loginctl` as a process are in [SystemdSchedulerServiceTest].
 */
class SystemdLingeringTest : FunSpec({

	val service = SystemdSchedulerService(startProcess = { error("No test here starts a process") })

	test("lingering is off when loginctl succeeds and answers Linger=no") {
		service.lingeringOff(0, "Linger=no\n").shouldBeTrue()
	}

	test("lingering is off when the answer comes with a Windows line ending or among other lines") {
		service.lingeringOff(0, "Linger=no\r\n").shouldBeTrue()
		service.lingeringOff(0, "Name=jan\nLinger=no\nState=active\n").shouldBeTrue()
	}

	test("lingering is not off when loginctl answers Linger=yes") {
		service.lingeringOff(0, "Linger=yes\n").shouldBeFalse()
	}

	test("a failed loginctl says nothing either way, whatever it wrote, as for a user logind does not know") {
		service.lingeringOff(1, "Failed to get user: User jan is not logged in or lingering.\n").shouldBeFalse()
		service.lingeringOff(1, "Linger=no\n").shouldBeFalse()
	}

	test("an answer without a Linger=no line says nothing either way") {
		service.lingeringOff(0, "").shouldBeFalse()
		service.lingeringOff(0, "Linger=nothing\nNoLinger=no\n").shouldBeFalse()
	}

	test("needsLingering asks loginctl about the user it was given, and is false where loginctl is missing") {
		val commands = FakeCommands()
		val systemd = SystemdSchedulerService(commands, userName = "jan")
		val question = "loginctl show-user jan --property=Linger"

		commands.answers[question] = 0 to "Linger=no\n"
		systemd.needsLingering().shouldBeTrue()
		commands.answers[question] = 0 to "Linger=yes\n"
		systemd.needsLingering().shouldBeFalse()
		commands.missing += "loginctl"
		systemd.needsLingering().shouldBeFalse()

		commands.calls shouldContainExactly List(3) { question }
	}

	test("Task Scheduler and launchd have no lingering to ask for") {
		WindowsTaskSchedulerService(FakeCommands()).needsLingering().shouldBeFalse()
		LaunchdSchedulerService(FakeCommands()).needsLingering().shouldBeFalse()
	}
})
