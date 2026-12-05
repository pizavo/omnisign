package cz.pizavo.omnisign.ui.platform

import io.github.vinceglb.filekit.PlatformFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * Unit tests for [readChosenFile], the desktop's read behind [importConfigArchive]: a dialog or a
 * read that fails is reported, never thrown.
 */
class ReadChosenFileTest : FunSpec({

    test("reads the chosen file") {
        val archive = File(tempdir(), "omnisign-config.zip").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val outcome = readChosenFile { PlatformFile(archive) }

        outcome.shouldBeInstanceOf<ReadOutcome.Read>().bytes shouldBe byteArrayOf(4, 5, 6)
    }

    test("a dismissed dialog reads nothing") {
        readChosenFile { null } shouldBe ReadOutcome.Cancelled
    }

    test("a file that cannot be read is reported, not thrown") {
        val missing = File(tempdir(), "omnisign-config.zip")

        val outcome = readChosenFile { PlatformFile(missing) }

        outcome.shouldBeInstanceOf<ReadOutcome.Failed>().reason.shouldNotBeBlank()
    }

    test("a dialog that fails is reported with its message, not thrown") {
        readChosenFile { throw IllegalStateException("No file dialog is available") } shouldBe
            ReadOutcome.Failed("No file dialog is available")
    }

    test("the cancellation of the calling coroutine still propagates") {
        shouldThrow<CancellationException> {
            readChosenFile { throw CancellationException("The window closed") }
        }
    }
})
