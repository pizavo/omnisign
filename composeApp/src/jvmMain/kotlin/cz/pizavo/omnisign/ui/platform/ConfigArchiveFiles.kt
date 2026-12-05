package cz.pizavo.omnisign.ui.platform

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.readBytes
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * JVM implementation — opens a native save dialog and writes the ZIP archive bytes through
 * [saveDocument], which reports a dialog or write that fails as [SaveOutcome.Failed].
 */
actual suspend fun exportConfigArchive(bytes: ByteArray, suggestedName: String): SaveOutcome =
    saveDocument(bytes, suggestedName, "zip", initialDirectory = null)

/**
 * JVM implementation — opens a native open dialog via FileKit and reads the chosen ZIP's bytes
 * through [readChosenFile].
 */
actual suspend fun importConfigArchive(): ReadOutcome =
    readChosenFile { FileKit.openFilePicker(type = FileKitType.File(extensions = listOf("zip"))) }

/**
 * Read the file [choose] returns, typically from an open dialog, reporting what goes wrong instead of
 * throwing it: a [choose] that throws, as a dialog that cannot open does, or a read that fails gives
 * [ReadOutcome.Failed], and no file, a dismissed dialog, gives [ReadOutcome.Cancelled]. The
 * cancellation of the calling coroutine still propagates.
 *
 * @param choose Picks the file to read, or returns `null` when the user picked none.
 */
internal suspend fun readChosenFile(choose: suspend () -> PlatformFile?): ReadOutcome =
    try {
        choose()?.let { ReadOutcome.Read(it.readBytes()) } ?: ReadOutcome.Cancelled
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "Reading the chosen file failed" }
        ReadOutcome.Failed(e.failureReason())
    }
