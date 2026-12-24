package cz.pizavo.omnisign.data.file

import cz.pizavo.omnisign.data.denyReading
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.io.IOException
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

/**
 * Verifies that [isDataFile] counts a regular file and a placeholder of cloud storage as holding data, also through a
 * symbolic link, and a directory, a socket and a file that is not there as not; and that [isSpecialFile] tells a file
 * that is there and holds none from one that is missing, an app execution alias among them, whose attributes cannot be
 * read. [isReadableDataFile] asks both that a file holds data and that this user may read it.
 *
 * No placeholder or alias is ever made: [withPlaceholder] and [withReparseTag] fake the tag that tells them. The specs
 * on links run only where the system lets them make one, and the one on a link to a placeholder only on a file system
 * with POSIX permissions ([withPlaceholder]).
 */
class DataFileTest : FunSpec({

	val root = tempdir().toPath().toRealPath()

	val links = try {
		root.resolve("probe-link").createSymbolicLinkPointingTo(root.resolve("probe-target"))
		true
	} catch (_: IOException) {
		false
	} catch (_: UnsupportedOperationException) {
		false
	}

	test("a regular file holds data and is no special file") {
		val file = root.resolve("doc.pdf").also { it.writeText("signed") }

		file.isDataFile() shouldBe true
		file.isSpecialFile() shouldBe false
	}

	test("a directory and a file that is not there hold no data, and are no special files") {
		val directory = root.resolve("folder").createDirectories()
		val missing = root.resolve("missing.pdf")

		directory.isDataFile() shouldBe false
		directory.isSpecialFile() shouldBe false
		missing.isDataFile() shouldBe false
		missing.isSpecialFile() shouldBe false
	}

	test("a directory whose tag is that of cloud storage is still a directory") {
		val directory = root.resolve("cloud-folder").createDirectories()

		withReparseTag(directory, CLOUD_PLACEHOLDER_TAG) {
			directory.isDataFile() shouldBe false
			directory.isSpecialFile() shouldBe false
		}
	}

	test("a placeholder of cloud storage holds data, although Java counts it as no regular file") {
		withPlaceholder("doc.pdf") { placeholder ->
			placeholder.isDataFile() shouldBe true
			placeholder.isSpecialFile() shouldBe false
		}
	}

	test("a placeholder is known by the tag of the file a symbolic link ends at, not by that of the link").config(
		enabledIf = { links && "posix" in root.fileSystem.supportedFileAttributeViews() },
	) {
		withPlaceholder("doc.pdf") { placeholder ->
			val link = root.resolve("placeholder-link.pdf").createSymbolicLinkPointingTo(placeholder)
			try {
				link.isDataFile() shouldBe true
				link.isSpecialFile() shouldBe false
			} finally {
				link.deleteIfExists()
			}
		}
	}

	test("the file of a socket holds no data and is a special file") {
		withSocketFile("doc.pdf") { socket ->
			socket.isDataFile() shouldBe false
			socket.isSpecialFile() shouldBe true
		}
	}

	test("a file whose attributes cannot be read is a special file only when its tag is that of one") {
		val unreadable = root.resolve("alias.pdf")

		withReparseTag(unreadable, APP_ALIAS_TAG) {
			unreadable.isSpecialFile() shouldBe true
			unreadable.isDataFile() shouldBe false
		}
		withReparseTag(unreadable, CLOUD_PLACEHOLDER_TAG) { unreadable.isSpecialFile() shouldBe false }
	}

	test("a file with data is a readable one only when this user may read it").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val file = root.resolve("readable.pdf").also { it.writeText("signed") }

		file.isReadableDataFile() shouldBe true
		val restore = denyReading(file)
		try {
			file.isReadableDataFile() shouldBe false
		} finally {
			restore()
		}
	}

	test("a placeholder this user may read is a readable file with data, and what holds no data never is") {
		withPlaceholder("doc.pdf") { placeholder ->
			placeholder.isReadableDataFile { it == placeholder } shouldBe true
			placeholder.isReadableDataFile { false } shouldBe false
		}
		withSocketFile("doc.pdf") { socket -> socket.isReadableDataFile { true } shouldBe false }
		root.isReadableDataFile { true } shouldBe false
		root.resolve("missing.pdf").isReadableDataFile { true } shouldBe false
	}

	test("a loop of symbolic links holds no data and is no special file").config(enabledIf = { links }) {
		val first = root.resolve("loop-a.pdf")
		val second = root.resolve("loop-b.pdf").createSymbolicLinkPointingTo(first)
		first.createSymbolicLinkPointingTo(second)

		first.isDataFile() shouldBe false
		first.isSpecialFile() shouldBe false
	}
})
