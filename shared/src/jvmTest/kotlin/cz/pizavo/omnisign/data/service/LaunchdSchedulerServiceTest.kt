package cz.pizavo.omnisign.data.service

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
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies the plist rendering of [LaunchdSchedulerService], that it reports launchd available, and which
 * `launchctl` commands an install and an uninstall run: a loaded agent whose property list would not change is
 * left alone, and an install that fails leaves the job as it was before.
 *
 * Every service here gets [FakeCommands] for the commands it runs and a temporary home folder, so no test starts a
 * process or touches the user's agents, and all of them run on every platform. What launchd itself does with the
 * agent is seen only on a real Mac and is not covered here.
 */
class LaunchdSchedulerServiceTest : FunSpec({

	val exe = "/Applications/OmniSign.app/Contents/MacOS/OmniSign"
	val agent = "gui/501/cz.pizavo.omnisign.renewal"
	val getUid = "id -u"
	val printAgent = "launchctl print $agent"
	val bootOut = "launchctl bootout $agent"

	/** The agent's property list under [home]. */
	fun plist(home: Path): Path = home / "Library" / "LaunchAgents" / "cz.pizavo.omnisign.renewal.plist"

	/** The command that loads the agent under [home]. */
	fun bootstrap(home: Path): String = "launchctl bootstrap gui/501 ${plist(home)}"

	/** Commands that answer for user 501, whose agent is [loaded] or not, calling [onCall] with each. */
	fun commandsOf(loaded: Boolean, onCall: (String) -> Unit = {}) = FakeCommands(onCall).apply {
		answers[getUid] = 0 to "501\n"
		if (!loaded) answers[printAgent] = 113 to "Could not find service in domain for user gui: 501\n"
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
		launchd.isInstalled().shouldBeFalse()

		launchd.install(exe, 2, 15, null)

		plist(home).readText() shouldBe service.renderPlist(exe, 2, 15, null)
		commands.calls shouldContainExactly listOf(getUid, printAgent, bootOut, bootstrap(home))
		launchd.isInstalled().shouldBeTrue()
	}

	test("install leaves a loaded agent alone when nothing about the job changes, as unloading it stops its run") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val commands = commandsOf(loaded = true)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null)

		commands.calls shouldContainExactly listOf(getUid, printAgent)
		plist(home).readText() shouldBe service.renderPlist(exe, 2, 0, null)
	}

	test("install loads an agent that is not loaded, though its property list would not change") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val commands = commandsOf(loaded = false)

		LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null)

		commands.calls shouldContainExactly listOf(getUid, printAgent, bootOut, bootstrap(home))
	}

	test("install loads a loaded agent again when the job changes, once the new property list is written") {
		val home = homeWithAgent(service.renderPlist(exe, 2, 0, null))
		val loaded = mutableListOf<String>()
		val commands = commandsOf(loaded = true) { call ->
			if (call == bootstrap(home)) loaded += plist(home).readText()
		}

		LaunchdSchedulerService(commands, userHome = home).install(exe, 3, 0, null)

		commands.calls shouldContainExactly listOf(getUid, printAgent, bootOut, bootstrap(home))
		loaded shouldContainExactly listOf(service.renderPlist(exe, 3, 0, null))
	}

	test("a new job that launchd does not load leaves no property list, which launchd would load at the next login") {
		val home = tempdir().toPath()
		val commands = commandsOf(loaded = false)
		commands.answers[bootstrap(home)] = 125 to "Bootstrap failed: 125: Domain does not support specified action\n"
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		val error = shouldThrow<IllegalStateException> { launchd.install(exe, 2, 0, null) }

		error.message shouldContain "Bootstrap failed: 125"
		plist(home).exists().shouldBeFalse()
		launchd.isInstalled().shouldBeFalse()
		commands.calls.count { it == bootstrap(home) } shouldBe 1
	}

	test("a loaded job gets its property list back before it is loaded again when an install fails") {
		val home = homeWithAgent("former agent")
		val loaded = mutableListOf<String>()
		val commands = commandsOf(loaded = true) { call ->
			if (call == bootstrap(home)) loaded += plist(home).readText()
		}
		commands.answers[bootstrap(home)] = 5 to "Bootstrap failed: 5: Input/output error\n"
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		shouldThrow<IllegalStateException> { launchd.install(exe, 2, 0, null) }

		loaded shouldContainExactly listOf(service.renderPlist(exe, 2, 0, null), "former agent")
		plist(home).readText() shouldBe "former agent"
		launchd.isInstalled().shouldBeTrue()
	}

	test("a job that is not loaded gets its property list back and is not loaded when an install fails") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = false)
		commands.answers[bootstrap(home)] = 119 to "Bootstrap failed: 119: Service is disabled\n"

		shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null)
		}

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
		commands.answers[bootstrap(home)] = 5 to "Bootstrap failed: 5: Input/output error\n"

		val error = shouldThrow<IllegalStateException> {
			LaunchdSchedulerService(commands, userHome = home).install(exe, 2, 0, null)
		}

		error.message shouldContain "Bootstrap failed: 5"
		error.suppressed.toList() shouldHaveSize 1
	}

	test("uninstall unloads the agent and deletes its property list from the home folder it was given") {
		val home = homeWithAgent("former agent")
		val commands = commandsOf(loaded = true)
		val launchd = LaunchdSchedulerService(commands, userHome = home)

		launchd.uninstall()

		commands.calls shouldContainExactly listOf(getUid, bootOut)
		launchd.isInstalled().shouldBeFalse()
	}
})
