package cz.pizavo.omnisign.ui.platform

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * Unit tests for [saveToChosenPath], the desktop's save behind [saveDocument], [exportConfigArchive]
 * and [exportTextToFile]: a dialog or a write that fails is reported, never thrown.
 */
class SaveToChosenPathTest : FunSpec({

    val bytes = byteArrayOf(1, 2, 3)

    test("writes the bytes to the chosen path, creating its folders") {
        val target = File(tempdir(), "backup/omnisign-config.zip")

        saveToChosenPath(bytes) { target.path } shouldBe SaveOutcome.Saved(target.path)

        target.readBytes() shouldBe bytes
    }

    test("a dismissed dialog writes nothing") {
        saveToChosenPath(bytes) { null } shouldBe SaveOutcome.Cancelled
    }

    test("a path that cannot be written is reported, not thrown") {
        val folder = tempdir()

        val outcome = saveToChosenPath(bytes) { folder.path }

        outcome.shouldBeInstanceOf<SaveOutcome.Failed>().reason.shouldNotBeBlank()
        folder.isDirectory shouldBe true
    }

    test("a dialog that fails is reported with its message, not thrown") {
        saveToChosenPath(bytes) { throw IllegalStateException("No file dialog is available") } shouldBe
            SaveOutcome.Failed("No file dialog is available")
    }

    test("a failure without a message is reported by its type") {
        saveToChosenPath(bytes) { throw IllegalStateException() } shouldBe SaveOutcome.Failed("IllegalStateException")
    }

    test("the cancellation of the calling coroutine still propagates") {
        shouldThrow<CancellationException> {
            saveToChosenPath(bytes) { throw CancellationException("The window closed") }
        }
    }
})
