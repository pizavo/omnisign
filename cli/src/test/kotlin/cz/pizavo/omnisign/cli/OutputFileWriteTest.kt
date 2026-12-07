package cz.pizavo.omnisign.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.exists
import kotlin.io.path.fileAttributesView
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/**
 * Verifies that [replaceFileContents] writes a command's result in one step, as it must when the result replaces
 * the only copy of a signed document: a failure leaves the file there as it was and nothing beside it, and a
 * success leaves the file with the permissions and links a write in place would. Where no new file can stand in for
 * the old one, it verifies that the file is written in place instead: a device, a file with other names, a file in
 * a directory where no new file can be made, and a file with an access control list of its own. Also verifies that
 * [failureReason] and [whatWasLeft] say why a write failed and what became of the file.
 *
 * The specs that need symbolic links run only where the system lets them make one, which Windows allows only with
 * a privilege, those on permissions only on a file system with POSIX permissions, and the one on access control
 * lists only on a file system with them, as Windows has.
 */
class OutputFileWriteTest : FunSpec({

	val root = tempdir().toPath()

	val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

	val acl = "acl" in FileSystems.getDefault().supportedFileAttributeViews()

	val windows = System.getProperty("os.name").startsWith("Windows")

	val links = try {
		root.resolve("probe-link").createSymbolicLinkPointingTo(root.resolve("probe-target"))
		true
	} catch (_: IOException) {
		false
	} catch (_: UnsupportedOperationException) {
		false
	}

	/** Make a new, empty directory named [name] for one test. */
	fun directory(name: String): Path = root.resolve(name).createDirectories()

	/**
	 * Keep this account from making new files in [dir], by its POSIX permissions or, on Windows, by an access control
	 * entry that denies it, until what this returns is closed.
	 */
	fun denyNewFiles(dir: Path): AutoCloseable {
		if (posix) {
			val permissions = dir.getPosixFilePermissions()
			dir.setPosixFilePermissions(PosixFilePermissions.fromString("r-xr-xr-x"))
			return AutoCloseable { dir.setPosixFilePermissions(permissions) }
		}
		val view = dir.fileAttributesView<AclFileAttributeView>()
		val entries = view.acl
		val account = dir.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
		view.acl = listOf(
			AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(account)
				.setPermissions(AclEntryPermission.ADD_FILE).build(),
		) + entries
		return AutoCloseable { view.acl = entries }
	}

	test("writes a new file, creating the directories it needs") {
		val file = directory("new").resolve("a/b/out.pdf")

		replaceFileContents(file, "signed".toByteArray())

		file.readText() shouldBe "signed"
	}

	test("replaces a file, leaving nothing else beside it") {
		val dir = directory("replace")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves a file as it was, and nothing beside it, when the new contents cannot be moved over it") {
		val dir = directory("refused")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		shouldThrow<FileSystemException> {
			replaceFileContents(file, "extended".toByteArray()) { _, target ->
				throw FileSystemException("$target", null, "it is in use")
			}
		}.reason shouldBe "it is in use"

		file.readText() shouldBe "original"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("leaves nothing behind when the contents of a new file cannot be moved into place") {
		val dir = directory("refused-new")

		shouldThrow<FileSystemException> {
			replaceFileContents(dir.resolve("out.pdf"), "signed".toByteArray()) { _, target ->
				throw FileSystemException("$target", null, "it is in use")
			}
		}

		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("replaces a file whose name is as long as a name may be") {
		val dir = directory("long-name")
		val file = dir.resolve("a".repeat(250) + ".pdf").also { it.writeText("original") }

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf(file.name)
	}

	test("writes a file with other names (hard links) in place, so that they all name the new contents") {
		val dir = directory("hard-links")
		listOf("out.pdf", "b".repeat(250) + ".pdf").forEachIndexed { index, name ->
			val file = dir.resolve(name).also { it.writeText("original") }
			val link = dir.resolve("link-$index.pdf").createLinkPointingTo(file)

			replaceFileContents(file, "extended".toByteArray())

			link.readText() shouldBe "extended"
		}
		dir.listDirectoryEntries().size shouldBe 4
	}

	test("writes a file in place in a directory where no new file can be made").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("no-new-files")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }

		denyNewFiles(dir).use { replaceFileContents(file, "extended".toByteArray()) }

		file.readText() shouldBe "extended"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("refuses a new file in a directory where no new file can be made, making nothing there").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("no-new-file")

		denyNewFiles(dir).use {
			shouldThrow<AccessDeniedException> { replaceFileContents(dir.resolve("out.pdf"), "signed".toByteArray()) }
		}

		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("writes a file in place whose access control list a new file would not have").config(enabledIf = { acl }) {
		val file = directory("acl").resolve("out.pdf").also { it.writeText("original") }
		val view = file.fileAttributesView<AclFileAttributeView>()
		val account = file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
		val entries = view.acl + AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(account)
			.setPermissions(AclEntryPermission.READ_DATA).build()
		view.acl = entries

		replaceFileContents(file, "extended".toByteArray())

		file.readText() shouldBe "extended"
		view.acl shouldBe entries
		file.parent.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("writes into a device in place, leaving it a device, as NUL on Windows and /dev/null elsewhere").config(
		enabledIf = { windows || (System.getProperty("user.name") != "root" && Path.of("/dev/null").exists()) },
	) {
		val dir = directory("device")
		val device = if (windows) dir.resolve("NUL") else Path.of("/dev/null")

		replaceFileContents(device, "signed".toByteArray())

		device.isRegularFile() shouldBe false
		dir.listDirectoryEntries().shouldBeEmpty()
	}

	test("says that a write in place which failed part way may have left the file incomplete").config(
		enabledIf = { System.getProperty("user.name") != "root" && Path.of("/dev/full").exists() },
	) {
		val failure = shouldThrow<IncompleteWriteException> {
			replaceFileContents(Path.of("/dev/full"), "signed".toByteArray())
		}

		failure.failureReason() shouldBe "No space left on device"
		failure.whatWasLeft() shouldBe "It was being written in place, so what is there now may be incomplete."
	}

	test("leaves a directory in the file's place as it was, and nothing it wrote beside it") {
		val dir = directory("in-the-way")
		val blocked = dir.resolve("out.pdf").createDirectories()
		blocked.resolve("keep.txt").writeText("kept")

		shouldThrow<FileSystemException> { replaceFileContents(blocked, "signed".toByteArray()) }
			.reason shouldBe "it is a directory"

		blocked.resolve("keep.txt").readText() shouldBe "kept"
		dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
	}

	test("refuses a file that cannot be written to, leaving it as it was").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = directory("read-only")
		val file = dir.resolve("out.pdf").also { it.writeText("original") }
		file.toFile().setReadOnly()
		try {
			shouldThrow<FileSystemException> { replaceFileContents(file, "signed".toByteArray()) }
				.reason shouldBe "it is read-only"

			file.readText() shouldBe "original"
			dir.listDirectoryEntries().map { it.name } shouldContainExactly listOf("out.pdf")
		} finally {
			file.toFile().setWritable(true)
		}
	}

	test("keeps the POSIX permissions of the file it replaces").config(enabledIf = { posix }) {
		val file = directory("permissions").resolve("out.pdf").also { it.writeText("original") }
		file.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r-----"))

		replaceFileContents(file, "extended".toByteArray())

		PosixFilePermissions.toString(file.getPosixFilePermissions()) shouldBe "rw-r-----"
	}

	test("gives a new file the permissions of a file written in place").config(enabledIf = { posix }) {
		val dir = directory("new-permissions")
		val writtenInPlace = dir.resolve("in-place.pdf").also { it.writeText("signed") }

		replaceFileContents(dir.resolve("out.pdf"), "signed".toByteArray())

		dir.resolve("out.pdf").getPosixFilePermissions() shouldBe writtenInPlace.getPosixFilePermissions()
	}

	test("replaces the file a symbolic link leads to, keeping the link").config(enabledIf = { links }) {
		val dir = directory("link")
		val file = dir.resolve("archive.pdf").also { it.writeText("original") }
		val link = dir.resolve("current.pdf").createSymbolicLinkPointingTo(file.fileName)

		replaceFileContents(link, "extended".toByteArray())

		link.isSymbolicLink() shouldBe true
		link.readSymbolicLink() shouldBe file.fileName
		file.readText() shouldBe "extended"
	}

	test("writes the file a dangling symbolic link names, keeping the link").config(enabledIf = { links }) {
		val dir = directory("dangling")
		val link = dir.resolve("current.pdf").createSymbolicLinkPointingTo(Path.of("archive.pdf"))

		replaceFileContents(link, "signed".toByteArray())

		link.isSymbolicLink() shouldBe true
		dir.resolve("archive.pdf").readText() shouldBe "signed"
	}

	test("follows a chain of as many symbolic links as it allows").config(enabledIf = { links }) {
		val dir = directory("chain")
		val file = dir.resolve("archive.pdf").also { it.writeText("original") }
		val start = (1..40).fold(file) { target, n ->
			dir.resolve("link-$n.pdf").createSymbolicLinkPointingTo(target.fileName)
		}

		replaceFileContents(start, "extended".toByteArray())

		file.readText() shouldBe "extended"
	}

	test("refuses a loop of symbolic links, leaving the links as they were").config(enabledIf = { links }) {
		val dir = directory("loop")
		val first = dir.resolve("first.pdf")
		val second = dir.resolve("second.pdf").createSymbolicLinkPointingTo(first.fileName)
		first.createSymbolicLinkPointingTo(second.fileName)

		shouldThrow<FileSystemException> { replaceFileContents(first, "signed".toByteArray()) }

		first.readSymbolicLink() shouldBe second.fileName
		second.readSymbolicLink() shouldBe first.fileName
		dir.listDirectoryEntries().map { it.name }.sorted() shouldContainExactly listOf("first.pdf", "second.pdf")
	}

	test("says why a write failed, in the words of the file system when it gives a reason") {
		FileSystemException("x", "y", "The file is being used by another process").failureReason() shouldBe
			"The file is being used by another process"
		AccessDeniedException("x").failureReason() shouldBe
			"access was denied: the account may not write there, or a program has it open"
		NoSuchFileException("missing-drive").failureReason() shouldBe "missing-drive does not exist"
		FileAlreadyExistsException("blocker").failureReason() shouldBe "blocker is not a directory"
		FileSystemException("x").failureReason() shouldBe "the file system refused to change x"
		IOException("No space left on device").failureReason() shouldBe "No space left on device"
		IOException().failureReason() shouldBe "an input or output error occurred"
		IncompleteWriteException(Path.of("out.pdf"), AccessDeniedException("out.pdf")).failureReason() shouldBe
			"access was denied: the account may not write there, or a program has it open"
	}

	test("says that a file was left as it was, unless a write in place failed part way") {
		IOException("No space left on device").whatWasLeft() shouldBe
			"Nothing was written there, and a file that was there is unchanged."
		IncompleteWriteException(Path.of("out.pdf"), IOException("No space left on device")).whatWasLeft() shouldBe
			"It was being written in place, so what is there now may be incomplete."
	}
})
