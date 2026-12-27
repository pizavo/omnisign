package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.div
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies how [SystemdSchedulerService] tells a timer the user switched off with `systemctl --user disable` from one
 * systemd cannot read, and that installing the job again leaves the first switched off, unless the user asked for it
 * to be on, and repairs the second.
 *
 * The service gets [FakeCommands] for the commands it runs and a temporary home folder, so no test starts a process
 * or touches the user's units, and all of them run on every platform.
 */
class SystemdSwitchedOffTest : FunSpec({

	val exe = "/opt/omnisign/bin/omnisign"
	val probe = "systemctl --user show-environment"
	val showTimer = "systemctl --user show omnisign-renewal.timer --property=LoadState --property=UnitFileState"
	val daemonReload = "systemctl --user daemon-reload"
	val enableTimer = "systemctl --user enable omnisign-renewal.timer"
	val startTimer = "systemctl --user start omnisign-renewal.timer"
	val stopTimer = "systemctl --user disable --now omnisign-renewal.timer"

	/** The answer of `systemctl show` for a timer whose unit is in [loadState] and whose file is in [unitFileState]. */
	fun answer(loadState: String, unitFileState: String) = 0 to "LoadState=$loadState\nUnitFileState=$unitFileState\n"

	/** The unit file under [home] that ends with [suffix], `service` or `timer`. */
	fun unit(home: Path, suffix: String): Path =
		home / ".config" / "systemd" / "user" / "omnisign-renewal.$suffix"

	/** A home folder that holds the units of a job set up before. */
	fun homeWithJob(): Path = tempdir().toPath().also { home ->
		unit(home, "service").apply { parent.createDirectories() }.writeText("former service")
		unit(home, "timer").writeText("former timer")
	}

	/** Commands of a systemd that says of the timer what [timer] holds. */
	fun commandsOf(timer: Pair<Int, String>) = FakeCommands().apply { answers[showTimer] = timer }

	test("the job is switched off when systemd has loaded its timer but nothing starts it any more") {
		listOf("disabled", "masked", "masked-runtime", "linked").forEach { state ->
			withClue(state) {
				SystemdSchedulerService(commandsOf(answer("loaded", state)), userHome = homeWithJob()).status() shouldBe
					SchedulerStatus.SWITCHED_OFF
			}
		}
	}

	test("a timer that systemd cannot read is not installed rather than switched off, whatever its file's state") {
		listOf(answer("loaded", "bad"), answer("bad-setting", "disabled"), answer("not-found", "")).forEach { timer ->
			withClue(timer.second) {
				SystemdSchedulerService(commandsOf(timer), userHome = homeWithJob()).status() shouldBe
					SchedulerStatus.NOT_INSTALLED
			}
		}
	}

	test("install gives a timer that is switched off its new units, which systemd reads, and leaves it switched off") {
		val home = homeWithJob()
		val commands = commandsOf(answer("loaded", "disabled"))

		SystemdSchedulerService(commands, userHome = home).install(exe, 3, 30, null, switchOn = false)

		unit(home, "service").readText() shouldContain "ExecStart=\"$exe\" renew"
		unit(home, "timer").readText() shouldContain "OnCalendar=*-*-* 03:30:00"
		commands.calls shouldContainExactly listOf(probe, showTimer, daemonReload)
	}

	test("install switches the timer on when the user asks for it") {
		val commands = commandsOf(answer("loaded", "disabled"))

		SystemdSchedulerService(commands, userHome = homeWithJob()).install(exe, 3, 30, null, switchOn = true)

		commands.calls shouldContainExactly listOf(probe, showTimer, daemonReload, enableTimer, startTimer)
	}

	test("install enables and starts a timer that is on, or that systemd could not read, without being asked to") {
		listOf(answer("loaded", "enabled"), answer("bad-setting", "enabled")).forEach { timer ->
			val commands = commandsOf(timer)

			SystemdSchedulerService(commands, userHome = homeWithJob()).install(exe, 3, 30, null, switchOn = false)

			withClue(timer.second) {
				commands.calls shouldContainExactly listOf(probe, showTimer, daemonReload, enableTimer, startTimer)
			}
		}
	}

	test("a job that is switched off gets its units back and stays off when systemd does not read the new ones") {
		val home = homeWithJob()
		val commands = commandsOf(answer("loaded", "disabled"))
		commands.firstAnswers[daemonReload] = mutableListOf(1 to "Access denied\n")

		shouldThrow<IllegalStateException> {
			SystemdSchedulerService(commands, userHome = home).install(exe, 3, 30, null, switchOn = false)
		}.message shouldContain "Access denied"

		unit(home, "service").readText() shouldBe "former service"
		unit(home, "timer").readText() shouldBe "former timer"
		commands.calls shouldContainExactly listOf(probe, showTimer, daemonReload, stopTimer, daemonReload)
	}
})
