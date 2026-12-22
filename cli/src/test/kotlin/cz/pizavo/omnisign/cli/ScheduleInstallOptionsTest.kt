package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.fileAttributesView
import kotlin.io.path.fileStore
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/**
 * Verifies how [ScheduleInstallOptions] reads the command line of `schedule install`: that a time the clock does not
 * have, a program that is missing, is a directory or may not be run, and a log file that is a directory are refused,
 * and that a relative path becomes absolute, so that the OS scheduler, which starts the job in a directory of its
 * own, finds the same file.
 *
 * The options are read by a command that only keeps them, so no test registers a job, whatever the options let
 * through. What `schedule install` does with them is in
 * [ScheduleInstallTest][cz.pizavo.omnisign.commands.schedule.ScheduleInstallTest].
 */
class ScheduleInstallOptionsTest : FunSpec({

	/** A command that takes [ScheduleInstallOptions] and only notes that it ran, once they were all accepted. */
	class Probe : CliktCommand(name = "probe") {
		/** The options read from the command line. */
		val options by ScheduleInstallOptions()

		/** Whether the command line was accepted and the command ran. */
		var ran: Boolean = false

		override fun run() {
			ran = true
		}
	}

	/** Whether the file system of [path] has POSIX permissions, as those of Linux and macOS do. */
	fun hasPosixPermissions(path: Path) = "posix" in path.fileSystem.supportedFileAttributeViews()

	/** Let the owner of the file at [path] read, write and run it, which a new file needs only on Linux and macOS. */
	fun makeRunnable(path: Path) {
		if (hasPosixPermissions(path)) path.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
	}

	/** Let the owner of the file at [path] do everything with it but run it. */
	fun makeNotRunnable(path: Path) {
		if (hasPosixPermissions(path)) {
			path.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------"))
		} else {
			val view = path.fileAttributesView<AclFileAttributeView>()
			view.acl = listOf(
				AclEntry.newBuilder()
					.setType(AclEntryType.ALLOW)
					.setPrincipal(view.owner)
					.setPermissions(AclEntryPermission.entries.toSet() - AclEntryPermission.EXECUTE)
					.build(),
			)
		}
	}

	/** Whether the tests can take the permission to run a file away, through POSIX permissions or an access list. */
	fun canTakePermissions(): Boolean {
		val folder = Path("build").toAbsolutePath()
		return hasPosixPermissions(folder) ||
			folder.fileStore().supportsFileAttributeView(AclFileAttributeView::class.java)
	}

	/** The options as read from [arguments], and how the command that read them ended. */
	fun read(vararg arguments: String) = Probe().let { it to it.test(arguments.toList(), width = 500) }

	test("without options the job runs at 02:00, writes no log file and leaves its program to be detected") {
		val (command, result) = read()

		result.statusCode shouldBe 0
		command.options.hour shouldBe 2
		command.options.minute shouldBe 0
		command.options.cliPath.shouldBeNull()
		command.options.logFile.shouldBeNull()
	}

	test("the first and the last hour and minute of the day are taken as given") {
		val (first) = read("--hour", "0", "--minute", "0")
		val (last) = read("--hour", "23", "--minute", "59")

		listOf(first.options.hour, first.options.minute) shouldBe listOf(0, 0)
		listOf(last.options.hour, last.options.minute) shouldBe listOf(23, 59)
	}

	test("an hour the clock does not have is refused, 24 for midnight among them") {
		listOf("24", "-1", "2.5").forEach { hour ->
			val (command, result) = read("--hour", hour)

			result.statusCode shouldBe 1
			result.stderr shouldContain "--hour"
			command.ran shouldBe false
		}
		read("--hour", "24").second.stderr shouldContain "24 is not in the valid range of 0 to 23"
	}

	test("a minute the clock does not have is refused") {
		listOf("60", "-1").forEach { minute ->
			val (command, result) = read("--minute", minute)

			result.statusCode shouldBe 1
			result.stderr shouldContain "$minute is not in the valid range of 0 to 59"
			command.ran shouldBe false
		}
	}

	test("a relative program and log file become absolute against the current directory") {
		withRelativeFile("omnisign") { typed, stored ->
			makeRunnable(Path(stored))

			val (command, result) = read("--cli-path", typed, "--log-file", "$typed.log")

			result.statusCode shouldBe 0
			command.options.cliPath shouldBe stored
			command.options.logFile shouldBe "$stored.log"
		}
	}

	test("an absolute program and log file stay as they are, the log file not needing to exist") {
		val folder = tempdir().toPath().toAbsolutePath()
		val program = (folder / "omnisign").apply { writeText("placeholder") }
		makeRunnable(program)
		val log = folder / "logs" / "renew.log"

		val (command, result) = read("--cli-path", program.toString(), "--log-file", log.toString())

		result.statusCode shouldBe 0
		command.options.cliPath shouldBe program.toString()
		command.options.logFile shouldBe log.toString()
	}

	test("a program that does not exist is refused") {
		val missing = tempdir().toPath() / "omnisign"

		val (command, result) = read("--cli-path", missing.toString())

		result.statusCode shouldBe 1
		result.stderr shouldContain "does not exist"
		command.ran shouldBe false
	}

	test("a program or log file that is a directory is refused, an empty path being the current one") {
		val folder = tempdir().toPath().toString()

		listOf("--cli-path", "--log-file").forEach { option ->
			listOf(folder, "").forEach { path ->
				val (command, result) = read(option, path)

				result.statusCode shouldBe 1
				result.stderr shouldContain option
				result.stderr shouldContain "is a directory"
				command.ran shouldBe false
			}
		}
	}

	test("a program the user may not run is refused").config(enabledIf = { canTakePermissions() }) {
		val program = (tempdir().toPath() / "omnisign.jar").apply { writeText("placeholder") }
		makeNotRunnable(program)

		val (command, result) = read("--cli-path", program.toString())

		result.statusCode shouldBe 1
		result.stderr shouldContain "is not a program you can run"
		command.ran shouldBe false
	}
})
