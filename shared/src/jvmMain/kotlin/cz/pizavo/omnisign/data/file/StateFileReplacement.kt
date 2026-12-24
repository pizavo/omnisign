package cz.pizavo.omnisign.data.file

import java.nio.file.FileSystemException
import java.nio.file.Path

/** How often [replaceStateFile] tries to move the new file into place before it writes into the old one. */
internal const val STATE_FILE_MOVE_ATTEMPTS: Int = 5

/** How long [replaceStateFile] waits before it tries again, in milliseconds. */
private const val MOVE_RETRY_MILLIS: Long = 20

/**
 * Replace the contents of [file], a small file in which the app keeps its own state, with [text] in one step, as
 * [replaceFileContents] does, so that a process killed meanwhile leaves what the file held rather than a part of
 * [text].
 *
 * Windows refuses to replace a file while another program has it open, if only to read it, as the desktop app does
 * with the renewal's state and as antivirus and backup programs do. [replaceFileContents] fails then, which suits a
 * document the user is told about, but would silently drop a save here. So the move is tried again for a moment,
 * long enough for a reader to finish with a small file, and [text] is then written into the file in place and forced
 * to disk, which Windows allows. Only a kill or a power cut in that instant could then cut the file short, and only a
 * program that reads it in that instant could find a part of [text]. A failure before the move, as on a full disk, is
 * not met this way, since writing in place would then lose what the file holds.
 *
 * @param file The file to replace or create.
 * @param text The complete new contents, written as UTF-8.
 * @param move Moves the new file over the old one, as [moveOver] does; specs pass one that is refused.
 * @throws java.io.IOException when the text cannot be written, as [replaceFileContents] throws it.
 */
internal fun replaceStateFile(file: Path, text: String, move: (Path, Path) -> Unit = ::moveOver) {
	val bytes = text.encodeToByteArray()
	replaceFileContents(file, bytes) { replacement, target ->
		if (!movedWithin(STATE_FILE_MOVE_ATTEMPTS) { move(replacement, target) }) writeInPlace(target, bytes)
	}
}

/**
 * Whether [move] succeeded within [attempts] tries, [MOVE_RETRY_MILLIS] apart, each of which the file system may
 * refuse.
 */
internal fun movedWithin(attempts: Int, move: () -> Unit): Boolean =
	(1..attempts).any { attempt ->
		if (attempt > 1) Thread.sleep(MOVE_RETRY_MILLIS)
		try {
			move()
			true
		} catch (_: FileSystemException) {
			false
		}
	}
