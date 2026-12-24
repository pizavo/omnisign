package cz.pizavo.omnisign.data.file

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Path
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Verifies that [moveOverRetrying] tries again for a moment while the file system refuses to replace a file, which
 * Windows does while another program has it open, and passes on the last refusal and any other failure.
 */
class RetriedMoveTest : FunSpec({

	/** A folder with a file `new`, which is to take the place of the file `old`. */
	fun folder(): Path = tempdir().toPath().apply {
		(this / "new").writeText("new")
		(this / "old").writeText("old")
	}

	test("moves the new file over the old one") {
		val dir = folder()

		moveOverRetrying(dir / "new", dir / "old")

		(dir / "old").readText() shouldBe "new"
		dir.listDirectoryEntries() shouldContainExactly listOf(dir / "old")
	}

	test("moves the file once where nothing refuses it") {
		var attempts = 0

		moveOverRetrying(Path.of("new"), Path.of("old")) { _, _ -> attempts++ }

		attempts shouldBe 1
	}

	test("tries again while the system refuses the move, up to the last attempt, over less than a few seconds") {
		val dir = folder()
		var attempts = 0
		val inUse = "The process cannot access the file because it is being used by another process"

		val taken = measureTime {
			moveOverRetrying(dir / "new", dir / "old") { replacement, target ->
				when {
					++attempts == MOVE_ATTEMPTS -> moveOver(replacement, target)
					attempts % 2 == 0 -> throw AccessDeniedException(target.toString())
					else -> throw FileSystemException(target.toString(), null, inUse)
				}
			}
		}

		attempts shouldBe MOVE_ATTEMPTS
		taken shouldBeGreaterThan 600.milliseconds
		taken shouldBeLessThan 5.seconds
		(dir / "old").readText() shouldBe "new"
	}

	test("throws the last refusal once every attempt was refused, leaving both files as they were") {
		val dir = folder()
		var attempts = 0

		shouldThrow<AccessDeniedException> {
			moveOverRetrying(dir / "new", dir / "old") { _, _ -> throw AccessDeniedException("refusal ${++attempts}") }
		}.file shouldBe "refusal $MOVE_ATTEMPTS"

		attempts shouldBe MOVE_ATTEMPTS
		(dir / "new").readText() shouldBe "new"
		(dir / "old").readText() shouldBe "old"
	}

	test("throws a failure that is no refusal of the file system at once") {
		var attempts = 0

		shouldThrow<IOException> {
			moveOverRetrying(Path.of("new"), Path.of("old")) { _, _ ->
				attempts++
				throw IOException("device error")
			}
		}.message shouldBe "device error"

		attempts shouldBe 1
	}
})
