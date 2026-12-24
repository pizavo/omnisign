package cz.pizavo.omnisign.data.file

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

/**
 * Verifies that [windowsReparseTag] reads the tag of a reparse point from the entry of its file, and tells nothing of
 * a file that is no reparse point, of one that does not exist, nor off Windows, where it calls nothing; and that
 * [holdsFileData] tells the reparse points that hold a file's data, the placeholders of cloud storage and the files
 * that deduplication or a storage manager moved, from links and special files, and [standsForSpecialFile] the special
 * files from both.
 *
 * The specs that read a tag run only on Windows, which keeps the file of a Unix domain socket as a reparse point.
 */
class WindowsReparseTagTest : FunSpec({

	val root = tempdir().toPath()

	val windows = System.getProperty("os.name").startsWith("Windows")

	test("reads the tag of the reparse point that the file of a Unix domain socket is").config(
		enabledIf = { windows },
	) {
		val dir = createTempDirectory("os")
		val socket = dir.resolve("s.sock")
		try {
			ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
				server.bind(UnixDomainSocketAddress.of(socket))

				windowsReparseTag(socket) shouldBe 0x80000023.toInt()
			}
		} finally {
			socket.deleteIfExists()
			dir.deleteIfExists()
		}
	}

	test("tells nothing of a file that is no reparse point, nor of one that does not exist").config(
		enabledIf = { windows },
	) {
		val file = root.resolve("out.pdf").also { it.writeText("signed") }

		windowsReparseTag(file).shouldBeNull()
		windowsReparseTag(root.resolve("missing.pdf")).shouldBeNull()
	}

	test("tells nothing off Windows").config(enabledIf = { !windows }) {
		val file = root.resolve("out.pdf").also { it.writeText("signed") }

		windowsReparseTag(file).shouldBeNull()
	}

	test("counts placeholders and moved files as holding data, and links and special files as not") {
		val cloudPlaceholder = 0x9000601A.toInt()
		val deduplicated = 0x80000013.toInt()
		val storageManaged = 0xC0000004.toInt()
		val symbolicLink = 0xA000000C.toInt()
		val wslLink = 0xA000001D.toInt()
		val special = listOf(0x80000023, 0x80000024, 0x80000025, 0x80000026, 0x80000014, 0x8000001B)

		holdsFileData(cloudPlaceholder) shouldBe true
		holdsFileData(deduplicated) shouldBe true
		holdsFileData(storageManaged) shouldBe true
		holdsFileData(symbolicLink) shouldBe false
		holdsFileData(wslLink) shouldBe false
		special.map { holdsFileData(it.toInt()) } shouldBe special.map { false }
	}

	test("counts the special files alone as such, not what holds data and not a link") {
		val special = listOf(0x80000023, 0x80000024, 0x80000025, 0x80000026, 0x80000014, 0x8000001B)
		val others = listOf(0x9000601A, 0x80000013, 0xC0000004, 0xA000000C, 0xA000001D, 0xA0000003)

		special.map { standsForSpecialFile(it.toInt()) } shouldBe special.map { true }
		others.map { standsForSpecialFile(it.toInt()) } shouldBe others.map { false }
	}
})
