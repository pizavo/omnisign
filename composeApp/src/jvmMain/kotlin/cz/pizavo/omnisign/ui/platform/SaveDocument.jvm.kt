package cz.pizavo.omnisign.ui.platform

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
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
 * instead of throwing it, as the other [saveToChosenPath] does with the bytes already made.
 *
 * @param bytes The bytes to write.
 * @param choose Picks the destination path, or returns `null` when the user picked none.
 */
internal suspend fun saveToChosenPath(bytes: ByteArray, choose: suspend () -> String?): SaveOutcome =
	saveToChosenPath(choose, EmptyCoroutineContext) { bytes }

/**
 * Write the bytes [produce] makes to the path [choose] returns, typically from a save dialog, reporting what goes
 * wrong instead of throwing it: a [choose] that throws, as a dialog that cannot open does, a [produce] that throws or
 * a write that fails gives [SaveOutcome.Failed], and no path, a dismissed dialog, gives [SaveOutcome.Cancelled]
 * without making the bytes at all. [produce] runs only once a path is chosen, and it and the write run in [context],
 * so that a caller on the main thread can keep both off it. The cancellation of the calling coroutine still
 * propagates.
 *
 * @param choose Picks the destination path, or returns `null` when the user picked none.
 * @param context The context [produce] and the write run in.
 * @param produce Makes the bytes to write.
 */
internal suspend fun saveToChosenPath(
	choose: suspend () -> String?,
	context: CoroutineContext,
	produce: () -> ByteArray,
): SaveOutcome {
	val path = try {
		choose()
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		logger.warn(e) { "The save dialog failed" }
		return SaveOutcome.Failed(e.failureReason())
	} ?: return SaveOutcome.Cancelled
	return withContext(context) {
		val bytes = try {
			produce()
		} catch (e: Exception) {
			logger.warn(e) { "Making the file to save failed" }
			return@withContext SaveOutcome.Failed(e.failureReason())
		}
		val error = writeBytesToPath(path, bytes)
		if (error != null) SaveOutcome.Failed(error) else SaveOutcome.Saved(path)
	}
}
