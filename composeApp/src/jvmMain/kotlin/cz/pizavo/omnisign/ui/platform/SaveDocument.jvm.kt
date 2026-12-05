package cz.pizavo.omnisign.ui.platform

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * JVM / desktop implementation — opens the native save dialog via [chooseSaveDestination] and writes
 * the bytes to the chosen path via [writeBytesToPath], both through [saveToChosenPath]. The desktop
 * always knows the destination, so it never returns [SaveOutcome.SavedNameUnknown].
 */
actual suspend fun saveDocument(
	bytes: ByteArray,
	suggestedName: String,
	extension: String,
	initialDirectory: String?,
): SaveOutcome = saveToChosenPath(bytes) { chooseSaveDestination(suggestedName, extension, initialDirectory) }

/**
 * Write [bytes] to the path [choose] returns, typically from a save dialog, reporting what goes wrong
 * instead of throwing it: a [choose] that throws, as a dialog that cannot open does, or a write that
 * fails gives [SaveOutcome.Failed], and no path, a dismissed dialog, gives [SaveOutcome.Cancelled].
 * The cancellation of the calling coroutine still propagates.
 *
 * @param bytes The bytes to write.
 * @param choose Picks the destination path, or returns `null` when the user picked none.
 */
internal suspend fun saveToChosenPath(bytes: ByteArray, choose: suspend () -> String?): SaveOutcome {
	val path = try {
		choose()
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		logger.warn(e) { "The save dialog failed" }
		return SaveOutcome.Failed(e.failureReason())
	} ?: return SaveOutcome.Cancelled
	val error = writeBytesToPath(path, bytes)
	return if (error != null) SaveOutcome.Failed(error) else SaveOutcome.Saved(path)
}
