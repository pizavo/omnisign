package cz.pizavo.omnisign.data.file

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.io.path.createDirectories
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.writeText

/**
 * Verifies that [windowsLinkCount] counts the names of a file through `GetFileInformationByHandle`, however long its
 * path, and tells nothing where Windows cannot, nor off Windows, where it calls nothing.
 */
class WindowsLinkCountTest : FunSpec({

	val root = tempdir().toPath()

	val windows = System.getProperty("os.name").startsWith("Windows")

	test("counts the names of a file, its hard links among them, however long its path").config(
		enabledIf = { windows },
	) {
		val dir = root.resolve("names").createDirectories()
		listOf("out.pdf", "c".repeat(250) + ".pdf").forEachIndexed { index, name ->
			val file = dir.resolve(name).also { it.writeText("signed") }
			windowsLinkCount(file) shouldBe 1

			val link = dir.resolve("link-$index.pdf").createLinkPointingTo(file)

			windowsLinkCount(file) shouldBe 2
			windowsLinkCount(link) shouldBe 2
		}
	}

	test("tells nothing of a file that does not exist, nor of a device").config(enabledIf = { windows }) {
		windowsLinkCount(root.resolve("missing.pdf")).shouldBeNull()
		windowsLinkCount(root.resolve("NUL")).shouldBeNull()
	}

	test("tells nothing off Windows").config(enabledIf = { !windows }) {
		val file = root.resolve("out.pdf").also { it.writeText("signed") }

		windowsLinkCount(file).shouldBeNull()
	}
})
