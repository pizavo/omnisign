package cz.pizavo.omnisign.data.file

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Path
import kotlin.io.path.div
import kotlin.io.path.inputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

/**
 * Verifies that [replaceStateFile] puts a new file in place of the old one, tries again while the system refuses
 * that, and writes into the old one only once it has been refused for a while, so that a save is neither cut short
 * by a kill nor dropped because another program has the file open.
 */
class StateFileReplacementTest : FunSpec({

	val canMark = tempdir().toPath().canMarkFiles()

	/** A marked file holding `old` in a folder of its own. */
	fun oldFile(): Path = (tempdir().toPath() / "state.json").apply {
		writeText("old")
		mark()
	}

	test("puts a new file with the text in place of the old one, leaving nothing else beside it")
		.config(enabled = canMark) {
			val file = oldFile()

			replaceStateFile(file, "nový")

			file.readText() shouldBe "nový"
			file.isMarked().shouldBeFalse()
			file.parent.listDirectoryEntries() shouldContainExactly listOf(file)
		}

	test("creates a file that does not exist yet, with the folders it needs") {
		val file = tempdir().toPath() / "nested" / "state.json"

		replaceStateFile(file, "new")

		file.readText() shouldBe "new"
	}

	test("tries again while the system refuses to replace the file, up to the last attempt").config(enabled = canMark) {
		val file = oldFile()
		var attempts = 0

		replaceStateFile(file, "new") { replacement, target ->
			if (++attempts < STATE_FILE_MOVE_ATTEMPTS) throw AccessDeniedException(target.toString())
			moveOver(replacement, target)
		}

		attempts shouldBe STATE_FILE_MOVE_ATTEMPTS
		file.readText() shouldBe "new"
		file.isMarked().shouldBeFalse()
		file.parent.listDirectoryEntries() shouldContainExactly listOf(file)
	}

	test("writes into the file when the system goes on refusing to replace it for a moment").config(enabled = canMark) {
		val file = oldFile()
		var attempts = 0

		val taken = measureTime {
			replaceStateFile(file, "new") { _, target ->
				attempts++
				throw AccessDeniedException(target.toString())
			}
		}

		attempts shouldBe STATE_FILE_MOVE_ATTEMPTS
		taken shouldBeGreaterThan 60.milliseconds
		file.readText() shouldBe "new"
		file.isMarked().shouldBeTrue()
		file.parent.listDirectoryEntries() shouldContainExactly listOf(file)
	}

	test("saves a file another program has open to read, which Windows refuses to replace") {
		val file = tempdir().toPath() / "state.json"
		file.writeText("old")

		file.inputStream().use { replaceStateFile(file, "new") }

		file.readText() shouldBe "new"
		file.parent.listDirectoryEntries() shouldContainExactly listOf(file)
	}

	test("leaves the file as it was when the move fails for another reason than a refusal") {
		val file = tempdir().toPath() / "state.json"
		file.writeText("old")

		shouldThrow<IOException> { replaceStateFile(file, "new") { _, _ -> throw IOException("device error") } }
			.message shouldBe "device error"

		file.readText() shouldBe "old"
		file.parent.listDirectoryEntries() shouldContainExactly listOf(file)
	}
})
