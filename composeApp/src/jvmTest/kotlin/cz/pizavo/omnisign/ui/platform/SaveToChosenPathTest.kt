package cz.pizavo.omnisign.ui.platform

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.asCoroutineDispatcher
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Unit tests for [saveToChosenPath], the desktop's save behind [saveDocument], [exportConfigArchive],
 * [exportTextToFile] and [exportSupportLogArchive]: a dialog, a write or the making of the bytes that fails is
 * reported, never thrown; the bytes are made only once a path is chosen, and they are made and written in the context
 * given, while the dialog stays with the caller.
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

    test("makes no bytes when the dialog is dismissed") {
        var made = false

        val outcome = saveToChosenPath({ null }, EmptyCoroutineContext) {
            made = true
            bytes
        }

        outcome shouldBe SaveOutcome.Cancelled
        made shouldBe false
    }

    test("a failure to make the bytes is reported with its message, and nothing is written") {
        val target = File(tempdir(), "omnisign-logs.zip")

        val outcome = saveToChosenPath({ target.path }, EmptyCoroutineContext) {
            throw IOException("The logs folder is gone")
        }

        outcome shouldBe SaveOutcome.Failed("The logs folder is gone")

        target.exists() shouldBe false
    }

    test("makes and writes the bytes in the context it is given, while the dialog stays with the caller") {
        val target = File(tempdir(), "omnisign-logs.zip")
        var choseOn: String? = null
        var madeOn: String? = null

        Executors.newSingleThreadExecutor { Thread(it, "omnisign-maker") }.asCoroutineDispatcher().use { maker ->
            val outcome = saveToChosenPath({
                choseOn = Thread.currentThread().name
                target.path
            }, maker) {
                madeOn = Thread.currentThread().name
                bytes
            }

            outcome shouldBe SaveOutcome.Saved(target.path)
        }

        madeOn.shouldNotBeNull() shouldStartWith "omnisign-maker"
        choseOn.shouldNotBeNull() shouldNotStartWith "omnisign-maker"
        target.readBytes() shouldBe bytes
    }
})
