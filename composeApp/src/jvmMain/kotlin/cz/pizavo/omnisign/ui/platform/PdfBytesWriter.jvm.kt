package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.data.file.IncompleteWriteException
import cz.pizavo.omnisign.data.file.WriteRefusedException
import cz.pizavo.omnisign.data.file.replaceFileContents
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.error_write_access_denied
import omnisign.composeapp.generated.resources.error_write_directory
import omnisign.composeapp.generated.resources.error_write_folder_gone
import omnisign.composeapp.generated.resources.error_write_link_loop
import omnisign.composeapp.generated.resources.error_write_not_folder
import omnisign.composeapp.generated.resources.error_write_part_way
import omnisign.composeapp.generated.resources.error_write_read_only
import omnisign.composeapp.generated.resources.error_write_refused
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import kotlin.io.path.Path

private val logger = KotlinLogging.logger {}

/**
 * JVM actual that writes [bytes] to the file at [path] through [replaceFileContents], creating the directories it
 * needs: into a new file beside it, which then takes its place in one step, so that a write that fails, on a full
 * disk or a share that drops for example, leaves a file that was there as it was instead of cut short. A file no new
 * file can stand in for, such as one with other names (hard links), is written in place. The write runs on
 * [Dispatchers.IO], so that forcing the file to disk, which can take seconds on a slow stick or share, never holds up
 * the thread that asked for it, as the UI thread does.
 *
 * Returns why the write failed ([writeFailureReason]) so the calling ViewModel can surface it in its error state.
 * Catches all [Throwable]s defensively — disk-write failures (permission, full volume, locked file) should never
 * crash the signing flow — except the cancellation of the caller, which reaches it as it would without the write.
 */
actual suspend fun writeBytesToPath(path: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
	try {
		replaceFileContents(Path(path), bytes)
		null
	} catch (e: Throwable) {
		logger.warn(e) { "Writing the chosen file failed" }
		e.writeFailureReason()
	}
}

/**
 * Why writing a file failed, for the user. A write in place that failed part way ([IncompleteWriteException]) says
 * that the file may now be incomplete, followed by why. A refusal of the writer ([WriteRefusedException]) and a
 * failure the file system gives no reason for (access denied, a folder that is not there, part of the path that is
 * a file, or another refusal) are worded in the user's language. Another failure of the file system gives the reason
 * it gave, which leaves out the name of the new file that was to take the file's place, and any other failure gives
 * [failureReason].
 */
internal actual suspend fun Throwable.writeFailureReason(): String = when (this) {
	is IncompleteWriteException -> getString(Res.string.error_write_part_way, failure.writeFailureReason())
	is WriteRefusedException -> getString(refusal.text)
	is AccessDeniedException -> getString(Res.string.error_write_access_denied)
	is NoSuchFileException -> getString(Res.string.error_write_folder_gone)
	is FileAlreadyExistsException -> getString(Res.string.error_write_not_folder)
	is FileSystemException -> reason ?: getString(Res.string.error_write_refused)
	else -> failureReason()
}

/**
 * The string that words this refusal of the writer in the user's language.
 */
private val WriteRefusedException.Refusal.text: StringResource
	get() = when (this) {
		WriteRefusedException.Refusal.DIRECTORY -> Res.string.error_write_directory
		WriteRefusedException.Refusal.READ_ONLY -> Res.string.error_write_read_only
		WriteRefusedException.Refusal.LINK_LOOP -> Res.string.error_write_link_loop
	}

/**
 * A short description of this failure for the user: its message, or its type's name when it has
 * none.
 */
internal fun Throwable.failureReason(): String = message ?: this::class.simpleName ?: "Unknown error"
