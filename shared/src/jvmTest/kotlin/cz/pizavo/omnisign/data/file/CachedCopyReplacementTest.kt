package cz.pizavo.omnisign.data.file

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Path
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies that [replaceCachedCopy] puts a new file in the place of a cached copy in one step or leaves the copy as
 * it was, and that it never writes into the old file, not even where [replaceFileContents] would.
 */
class CachedCopyReplacementTest : FunSpec({

	/** A cached copy, alone in a directory of the test's own, that holds `old`. */
	fun copy(): Path = (tempdir().toPath() / "copy").apply { writeText("old") }

	test("puts the new contents in the place of the copy, leaving nothing else beside it") {
		val copy = copy()

		replaceCachedCopy(copy, "new".encodeToByteArray())

		copy.readText() shouldBe "new"
		copy.parent.listDirectoryEntries() shouldContainExactly listOf(copy)
	}

	test("stores the first copy, creating the directory it belongs in") {
		val copy = tempdir().toPath() / "cache" / "lists" / "copy"

		replaceCachedCopy(copy, "new".encodeToByteArray())

		copy.readText() shouldBe "new"
		copy.parent.listDirectoryEntries() shouldContainExactly listOf(copy)
	}

	test("never writes into the old file, so another name of it still holds what the copy held") {
		val copy = copy()
		val otherName = copy.resolveSibling("other-name").createLinkPointingTo(copy)

		replaceCachedCopy(copy, "new".encodeToByteArray())

		copy.readText() shouldBe "new"
		otherName.readText() shouldBe "old"
		copy.parent.listDirectoryEntries() shouldContainExactlyInAnyOrder listOf(copy, otherName)
	}

	test("leaves the copy as it was, and nothing beside it, when the new file cannot take its place") {
		listOf(AccessDeniedException("copy"), IOException("No space left on device")).forEach { failure ->
			val copy = copy()
			var moved = ""

			shouldThrow<IOException> {
				replaceCachedCopy(copy, "new".encodeToByteArray()) { replacement, target ->
					moved = "${replacement.readText()} over ${target.readText()}"
					throw failure
				}
			} shouldBe failure

			moved shouldBe "new over old"
			copy.readText() shouldBe "old"
			copy.parent.listDirectoryEntries() shouldContainExactly listOf(copy)
		}
	}
})
