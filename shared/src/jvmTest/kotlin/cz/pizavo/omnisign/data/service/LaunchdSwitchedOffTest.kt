package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies how [LaunchdSchedulerService] learns that the user switched the agent off with `launchctl disable`, that
 * installing the job again leaves it switched off unless the user asked for it to be on, and that a mark launchd
 * kept of an earlier job does not stop a new one from being loaded.
 *
 * The service gets [FakeCommands] for the commands it runs and a temporary home folder, so no test starts a process
 * or touches the user's agents, and all of them run on every platform. The answers follow Apple's documentation and
 * reports of its users; what launchd itself does with the mark is seen only on a real Mac.
 */
class LaunchdSwitchedOffTest : FunSpec({

	val exe = "/Applications/OmniSign.app/Contents/MacOS/OmniSign"
	val label = "cz.pizavo.omnisign.renewal"
	val getUid = "id -u"
	val printDisabled = "launchctl print-disabled gui/501"
	val printAgent = "launchctl print gui/501/$label"
	val enable = "launchctl enable gui/501/$label"
	val disable = "launchctl disable gui/501/$label"
	val bootOut = "launchctl bootout gui/501/$label"

	/** The agent's property list under [home]. */
	fun plist(home: Path): Path = home / "Library" / "LaunchAgents" / "$label.plist"

	/** The command that loads the agent under [home]. */
	fun bootstrap(home: Path): String = "launchctl bootstrap gui/501 ${plist(home)}"

	/** What `launchctl print-disabled` answers when it lists [name] with [mark] among other services. */
	fun marked(mark: String, name: String = label): Pair<Int, String> =
		0 to "disabled services = {\n\t\"com.example.agent\" => $mark\n\t\"$name\" => $mark\n}\n"

	/**
	 * Commands that answer for user 501, calling [onCall] with each. launchd has marked the agent as switched off,
	 * and has it loaded the first time a service asks when [loaded], and not afterwards.
	 */
	fun commandsOf(loaded: Boolean = false, onCall: (String) -> Unit = {}) = FakeCommands(onCall).apply {
		answers[getUid] = 0 to "501\n"
		answers[printDisabled] = marked("disabled")
		answers[printAgent] = 113 to "Could not find service in domain for user gui: 501\n"
		if (loaded) firstAnswers[printAgent] = mutableListOf(0 to "state = not running\n")
	}

	/** A home folder that holds the property list of an agent set up before, holding [contents]. */
	fun homeWithAgent(contents: String = "former agent"): Path = tempdir().toPath().also { home ->
		plist(home).apply { parent.createDirectories() }.writeText(contents)
	}

	/** The property list of a job that runs at [hour] o'clock. */
	fun plistAt(hour: Int): String = LaunchdSchedulerService(FakeCommands()).renderPlist(exe, hour, 0, null)

	test("the job is switched off when launchd marks its agent so, as older and as newer versions of macOS do") {
		listOf(
			marked("true") to SchedulerStatus.SWITCHED_OFF,
			marked("disabled") to SchedulerStatus.SWITCHED_OFF,
			marked("false") to SchedulerStatus.INSTALLED,
			marked("enabled") to SchedulerStatus.INSTALLED,
			marked("disabled", name = "$label.other") to SchedulerStatus.INSTALLED,
			(0 to "disabled services = {\n}\n") to SchedulerStatus.INSTALLED,
		).forEach { (answer, status) ->
			val commands = commandsOf().apply { answers[printDisabled] = answer }
			withClue(answer.second) {
				LaunchdSchedulerService(commands, userHome = homeWithAgent()).status() shouldBe status
				commands.calls shouldContainExactly listOf(getUid, printDisabled)
			}
		}
	}

	test("a job without a property list is not installed, whatever mark launchd kept, and launchd is not asked") {
		val commands = commandsOf()

		LaunchdSchedulerService(commands, userHome = tempdir().toPath()).status() shouldBe SchedulerStatus.NOT_INSTALLED

		commands.calls.shouldBeEmpty()
	}

	test("a job counts as installed where launchd cannot be asked whether it is switched off") {
		val failing = commandsOf().apply { answers[printDisabled] = 1 to marked("disabled").second }
		val absent = commandsOf().apply { missing += "launchctl" }

		listOf(failing, absent).forEach { commands ->
			LaunchdSchedulerService(commands, userHome = homeWithAgent()).status() shouldBe SchedulerStatus.INSTALLED
		}
	}

	test("install writes the new property list of a job that is switched off and does not load it") {
		val home = homeWithAgent()
		val commands = commandsOf(loaded = true)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = false)

		plist(home).readText() shouldBe plistAt(3)
		commands.calls shouldContainExactly listOf(getUid, printDisabled)
	}

	test("install takes the mark away before it loads the agent when the user asks for the job to be on") {
		val home = homeWithAgent()
		val commands = commandsOf()

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = true)

		plist(home).readText() shouldBe plistAt(3)
		commands.calls shouldContainExactly
			listOf(getUid, printDisabled, printAgent, enable, bootOut, printAgent, bootstrap(home))
	}

	test("install sets a new job up switched on, though launchd kept the mark of an earlier one") {
		val home = tempdir().toPath()
		val commands = commandsOf()

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = false)

		commands.calls shouldContainExactly
			listOf(getUid, printDisabled, printAgent, enable, bootOut, printAgent, bootstrap(home))
	}

	test("install only takes the mark away from an agent that is still loaded with the same property list") {
		val home = homeWithAgent(plistAt(3))
		val commands = commandsOf(loaded = true)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = true)

		commands.calls shouldContainExactly listOf(getUid, printDisabled, printAgent, enable)
	}

	test("install changes nothing when launchd does not take the mark away") {
		val home = homeWithAgent()
		val commands = commandsOf().apply { answers[enable] = 1 to "Could not enable service: 1\n" }

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = true)
		}

		error.message shouldContain "Could not enable service: 1"
		plist(home).readText() shouldBe "former agent"
		commands.calls.last() shouldBe enable
	}

	test("a job that could not be switched on is switched off again, with its former property list") {
		listOf(false, true).forEach { loaded ->
			withClue("loaded: $loaded") {
				val home = homeWithAgent()
				val left = mutableListOf<String>()
				val commands = commandsOf(loaded) { call -> if (call == disable) left += plist(home).readText() }
				commands.answers[bootstrap(home)] = 5 to "Bootstrap failed: 5: Input/output error\n"

				val error = shouldThrow<IllegalStateException> {
					LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = true)
				}

				error.message shouldContain "Bootstrap failed: 5"
				error.message shouldNotContain "log in again"
				left shouldContainExactly listOf("former agent")
				commands.calls.last() shouldBe disable
			}
		}
	}

	test("a job that is on is not switched off when its install fails, which says so when it no longer runs") {
		listOf(false, true).forEach { loaded ->
			withClue("loaded: $loaded") {
				val home = homeWithAgent()
				val commands = commandsOf(loaded).apply {
					answers[printDisabled] = marked("enabled")
					answers[bootstrap(home)] = 5 to "Bootstrap failed: 5: Input/output error\n"
				}

				val error = shouldThrow<IllegalStateException> {
					LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = true)
				}

				commands.calls.filter { it == enable || it == disable }.shouldBeEmpty()
				commands.calls.count { it == bootstrap(home) } shouldBe if (loaded) 2 else 1
				error.message.orEmpty().contains("log in again") shouldBe loaded
			}
		}
	}

	test("uninstall removes a job that is switched off like any other") {
		val home = homeWithAgent()

		LaunchdSchedulerService(commandsOf(), userHome = home).uninstall()

		plist(home).exists().shouldBeFalse()
	}
})
