package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the plist rendering of [LaunchdSchedulerService], that it reports launchd available, and which
 * `launchctl` commands an install and an uninstall run: a loaded agent whose property list would not change is
 * left alone, a changed one is loaded once the run it stops has ended, an install that fails leaves the job as it
 * was before, and an uninstall that launchd does not carry out fails and deletes nothing.
 *
 * Every service here gets [FakeCommands] for the commands it runs and a temporary home folder, so no test starts a
 * process or touches the user's agents, and all of them run on every platform. What launchd itself does with the
 * agent is seen only on a real Mac and is not covered here.
 */
class LaunchdSchedulerServiceTest : FunSpec({

	val exe = "/Applications/OmniSign.app/Contents/MacOS/OmniSign"
	val agent = "gui/501/cz.pizavo.omnisign.renewal"
	val getUid = "id -u"
	val printDisabled = "launchctl print-disabled gui/501"
	val printAgent = "launchctl print $agent"
	val bootOut = "launchctl bootout $agent"

	/** The agent's property list under [home]. */
	fun plist(home: Path): Path = home / "Library" / "LaunchAgents" / "cz.pizavo.omnisign.renewal.plist"

	/** The command that loads the agent under [home]. */
	fun bootstrap(home: Path): String = "launchctl bootstrap gui/501 ${plist(home)}"

	/** What `launchctl print` answers while the agent is loaded. */
	val loadedAgent = 0 to "state = running\n"

	/** What `launchctl bootout` answers while the run it stops is still ending. */
	val stillEnding = 36 to "Boot-out failed: 36: Operation now in progress\n"

	/** What `launchctl bootstrap` answers when launchd refuses the agent. */
	val refused = 5 to "Bootstrap failed: 5: Input/output error\n"

	/** What an install that fails adds when it leaves a job that was loaded before unloaded. */
	val formerJobNotLoaded =
		"The former job could not be loaded again either, so it does not run before you log in again."

	/**
	 * Commands that answer for user 501, calling [onCall] with each. Their agent is [loaded] the first time a
	 * service asks, or not, and gone afterwards.
	 */
	fun commandsOf(loaded: Boolean, onCall: (String) -> Unit = {}) = FakeCommands(onCall).apply {
		answers[getUid] = 0 to "501\n"
		answers[printAgent] = 113 to "Could not find service in domain for user gui: 501\n"
		if (loaded) firstAnswers[printAgent] = mutableListOf(loadedAgent)
	}

	/** A home folder that holds the property list of an agent set up before, holding [contents]. */
	fun homeWithAgent(contents: String): Path = tempdir().toPath().also { home ->
		plist(home).apply { parent.createDirectories() }.writeText(contents)
	}

	val service = LaunchdSchedulerService(FakeCommands(), userHome = tempdir().toPath())

	test("renderPlist sets the label, program arguments and calendar interval") {
		val plist = service.renderPlist("/usr/local/bin/omnisign", 2, 15, null)
		plist shouldContain "<string>cz.pizavo.omnisign.renewal</string>"
		plist shouldContain "<string>/usr/local/bin/omnisign</string>"
		plist shouldContain "<string>renew</string>"
		plist shouldContain "<key>Hour</key>"
		plist shouldContain "<integer>2</integer>"
		plist shouldContain "<key>Minute</key>"
		plist shouldContain "<integer>15</integer>"
		plist shouldNotContain "StandardOutPath"
	}

	test("renderPlist sets RunAtLoad, so a run missed while the Mac was off is made up at the next login") {
		val plist = service.renderPlist("/usr/local/bin/omnisign", 2, 0, null)
		plist shouldContain "\t</dict>\n\t<key>RunAtLoad</key>\n\t<true/>\n</dict>\n</plist>"
	}

	test("renderPlist keeps RunAtLoad in the agent's own dictionary when it redirects output to a log file") {
		val plist = service.renderPlist("/usr/local/bin/omnisign", 2, 0, "/var/log/omnisign.log")
		plist shouldContain "\n\t<key>RunAtLoad</key>\n\t<true/>\n\t<key>StandardOutPath</key>\n"
	}

	test("renderPlist redirects output to the log file when provided") {
		val plist = service.renderPlist("/usr/local/bin/omnisign", 2, 0, "/var/log/omnisign.log")
		plist shouldContain "<key>StandardOutPath</key>"
		plist shouldContain "<string>/var/log/omnisign.log</string>"
		plist shouldContain "<key>StandardErrorPath</key>"
	}

	test("renderPlist escapes XML metacharacters in paths") {
		val plist = service.renderPlist("/opt/a&b/omnisign", 2, 0, null)
		plist shouldContain "<string>/opt/a&amp;b/omnisign</string>"
	}

	test("isAvailable is true, as every macOS installation has launchd") {
		service.isAvailable().shouldBeTrue()
	}

	test("install writes the property list, with the folders it needs, and loads the agent") {
		val home = tempdir().toPath()
		val commands = commandsOf(loaded = false)
		val launchd = LaunchdSchedulerService(commands, userHome = home)
		launchd.status() shouldBe SchedulerStatus.NOT_INSTALLED

		launchd.install(exe, 2, 15, null, switchOn = false)

		plist(home).readText() shouldBe service.renderPlist(exe, 2, 15, null)
		commands.calls shouldContainExactly
			listOf(getUid, printDisabled, printAgent, bootOut, printAgent, bootstrap(home))
		launchd.status() shouldBe SchedulerStatus.INSTALLED
	}

	test("install leaves a loaded agent alone when nothing about the job changes, as unloading it stops its run") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val commands = commandsOf(loaded = true)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)

		commands.calls shouldContainExactly listOf(getUid, printDisabled, printAgent)
		plist(home).readText() shouldBe service.renderPlist(exe, 2, 0, null)
	}

	test("install loads an agent that is not loaded, though its property list would not change") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val commands = commandsOf(loaded = false)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)

		commands.calls shouldContainExactly
			listOf(getUid, printDisabled, printAgent, bootOut, printAgent, bootstrap(home))
	}

	test("install loads a loaded agent again when the job changes, once the new property list is written") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val loaded = mutableListOf<String>()
		val commands = commandsOf(loaded = true) { call ->
			if (call == bootstrap(home)) loaded += plist(home).readText()
		}

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = false)

		commands.calls shouldContainExactly
			listOf(getUid, printDisabled, printAgent, bootOut, printAgent, bootstrap(home))
		loaded shouldContainExactly listOf(service.renderPlist(exe, 3, 0, null))
	}

	test("install loads a changed agent only once the run it stops has ended, as launchd refuses it before") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val commands = commandsOf(loaded = true)
		commands.firstAnswers[bootOut] = mutableListOf(stillEnding, stillEnding)
		commands.firstAnswers[printAgent] = mutableListOf(loadedAgent, loadedAgent)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null, switchOn = false)

		commands.calls shouldContainExactly listOf(
			getUid, printDisabled, printAgent,
			bootOut, bootOut, bootOut, printAgent, bootOut, printAgent,
			bootstrap(home),
		)
	}

	test("install waits only so long for a run that does not end, and says that the former job is not loaded")
		.config(timeout = 20.seconds, blockingTest = true) {
			val home = homeWithAgent("former agent")
			val commands = commandsOf(loaded = true)
			commands.answers[bootOut] = stillEnding
			commands.answers[bootstrap(home)] = 37 to "Bootstrap failed: 37: Operation already in progress\n"
			val launchd = LaunchdSchedulerService(commands, userHome = home, unloadTimeout = 50.milliseconds)

			val error = shouldThrow<IllegalStateException> { launchd.install(exe, 2, 0, null, switchOn = false) }

			error.message shouldContain "Bootstrap failed: 37: Operation already in progress\n$formerJobNotLoaded"
			plist(home).readText() shouldBe "former agent"
		}

	test("a new job that launchd does not load leaves no property list, which launchd would load at the next login") {
		val home = tempdir().toPath()
		val commands = commandsOf(loaded = false)
		commands.answers[bootstrap(home)] = 125 to "Bootstrap failed: 125: Domain does not support specified action\n"
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		val error = shouldThrow<IllegalStateException> { launchd.install(exe, 2, 0, null, switchOn = false) }

		error.message shouldContain "Bootstrap failed: 125"
		plist(home).exists().shouldBeFalse()
		launchd.status() shouldBe SchedulerStatus.NOT_INSTALLED
		commands.calls.count { it == bootstrap(home) } shouldBe 1
	}

	test("a loaded job gets its property list back before it is loaded again when an install fails") {
		val home = homeWithAgent("former agent")
		val loaded = mutableListOf<String>()
		val commands = commandsOf(loaded = true) { call ->
			if (call == bootstrap(home)) loaded += plist(home).readText()
		}
		commands.firstAnswers[bootstrap(home)] = mutableListOf(refused)
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		val error = shouldThrow<IllegalStateException> { launchd.install(exe, 2, 0, null, switchOn = false) }

		error.message shouldNotContain "log in again"
		loaded shouldContainExactly listOf(service.renderPlist(exe, 2, 0, null), "former agent")
		plist(home).readText() shouldBe "former agent"
		launchd.status() shouldBe SchedulerStatus.INSTALLED
	}

	test("a loaded job stays loaded when its new property list cannot be written") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = true) { call ->
			if (call == printAgent && !plist(home).isDirectory()) {
				plist(home).deleteExisting()
				(plist(home).createDirectory() / "in-the-way").writeText("")
			}
		}
		commands.answers[printAgent] = loadedAgent

		val error = shouldThrow<IOException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldNotContain "log in again"
		error.suppressed.toList() shouldHaveSize 1
		commands.calls shouldContainExactly listOf(getUid, printDisabled, printAgent, printAgent)
	}

	test("a job that launchd does not let go of is not said to be gone when its install fails")
		.config(timeout = 20.seconds, blockingTest = true) {
			val home = homeWithAgent("former agent")
			val commands = commandsOf(loaded = true)
			commands.answers[printAgent] = loadedAgent
			commands.answers[bootOut] = 1 to "Boot-out failed: 1: Operation not permitted\n"
			commands.answers[bootstrap(home)] = refused
			val launchd = LaunchdSchedulerService(commands, userHome = home, unloadTimeout = 50.milliseconds)

			val error = shouldThrow<IllegalStateException> { launchd.install(exe, 2, 0, null, switchOn = false) }

			error.message shouldContain "Bootstrap failed: 5"
			error.message shouldNotContain "log in again"
			plist(home).readText() shouldBe "former agent"
		}

	test("a failed install says that the job it unloaded is gone when launchctl can no longer be started") {
		val home = homeWithAgent("former agent")
		lateinit var commands: FakeCommands
		commands = commandsOf(loaded = true) { call -> if (call == bootOut) commands.missing += "launchctl" }

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldBe "Cannot run program \"launchctl\"\n$formerJobNotLoaded"
		plist(home).readText() shouldBe "former agent"
	}

	test("a failed install says that the job it unloaded is gone when its property list cannot be put back") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = true) { call ->
			if (call == bootstrap(home)) {
				plist(home).deleteExisting()
				(plist(home).createDirectory() / "in-the-way").writeText("")
			}
		}
		commands.answers[bootstrap(home)] = refused

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldContain "Bootstrap failed: 5: Input/output error\n$formerJobNotLoaded"
		commands.calls.count { it == bootstrap(home) } shouldBe 1
	}

	test("a job gets its property list back also when launchctl can no longer be started") {
		val home = homeWithAgent("former agent")
		lateinit var commands: FakeCommands
		commands = commandsOf(loaded = false) { call -> if (call == bootOut) commands.missing += "launchctl" }

		shouldThrow<IOException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		plist(home).readText() shouldBe "former agent"
	}

	test("a loaded job whose property list is gone leaves none and is not loaded again when an install fails") {
		val home = tempdir().toPath()
		val commands = commandsOf(loaded = true)
		commands.answers[bootstrap(home)] = refused

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldNotContain "log in again"
		plist(home).exists().shouldBeFalse()
		commands.calls.count { it == bootstrap(home) } shouldBe 1
	}

	test("a job that is not loaded gets its property list back and is not loaded when an install fails") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = false)
		commands.answers[bootstrap(home)] = 119 to "Bootstrap failed: 119: Service is disabled\n"

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldNotContain "log in again"
		plist(home).readText() shouldBe "former agent"
		commands.calls.count { it == bootstrap(home) } shouldBe 1
	}

	test("install says why it failed even when the property list cannot be put back") {
		val home = tempdir().toPath()
		val commands = commandsOf(loaded = false) { call ->
			if (call == bootstrap(home)) {
				plist(home).deleteExisting()
				(plist(home).createDirectory() / "in-the-way").writeText("")
			}
		}
		commands.answers[bootstrap(home)] = refused

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null, switchOn = false)
		}

		error.message shouldContain "Bootstrap failed: 5"
		error.message shouldNotContain "log in again"
		error.suppressed.toList() shouldHaveSize 1
	}

	test("uninstall unloads the agent and deletes its property list from the home folder it was given") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = false)
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		launchd.uninstall()

		commands.calls shouldContainExactly listOf(getUid, bootOut, printAgent)
		launchd.status() shouldBe SchedulerStatus.NOT_INSTALLED
	}

	test("uninstall waits until the run it stops has ended before it deletes the property list") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = true)
		commands.firstAnswers[bootOut] = mutableListOf(stillEnding)
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		launchd.uninstall()

		commands.calls shouldContainExactly listOf(getUid, bootOut, bootOut, printAgent, bootOut, printAgent)
		launchd.status() shouldBe SchedulerStatus.NOT_INSTALLED
	}

	test("uninstall fails and leaves the property list when launchd still has the agent loaded afterwards")
		.config(timeout = 20.seconds, blockingTest = true) {
			val home = homeWithAgent("former agent")
			val commands = commandsOf(loaded = false)
			commands.answers[bootOut] = 1 to "Boot-out failed: 1: Operation not permitted\n"
			commands.answers[printAgent] = loadedAgent
			val launchd = LaunchdSchedulerService(commands, userHome = home, unloadTimeout = 50.milliseconds)

			val error = shouldThrow<IllegalStateException> { launchd.uninstall() }

			error.message shouldContain "launchd still has it loaded"
			error.message shouldContain bootOut
			plist(home).readText() shouldBe "former agent"
			launchd.status() shouldBe SchedulerStatus.INSTALLED
		}

	test("uninstall deletes the property list where launchctl cannot be started, as nothing is loaded then") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = false).apply { missing += "launchctl" }

		LaunchdSchedulerService(commands, userHome = home).uninstall()

		plist(home).exists().shouldBeFalse()
	}
})
