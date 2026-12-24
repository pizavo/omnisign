package cz.pizavo.omnisign.data.file

import java.nio.file.FileSystemException
import java.nio.file.Path

/** How often [moveOverRetrying] tries to move the new file into place before it gives up. */
internal const val MOVE_ATTEMPTS: Int = 6

/** How long [moveOverRetrying] waits before its second try, in milliseconds; the wait doubles after each. */
private const val FIRST_MOVE_RETRY_MILLIS: Long = 25

/**
 * Move [replacement] over [target] as [moveOver] does, trying again while the file system refuses it, up to
 * [MOVE_ATTEMPTS] tries over about three quarters of a second.
 *
 * Windows refuses to move or replace a file that another program holds open without sharing its deletion, as a virus
 * scanner, a search indexer or another OmniSign process that reads the file can hold it for a moment.
 *
 * @param move Moves the new file over the old one, as [moveOver] does; specs pass one that is refused.
 * @throws FileSystemException the last refusal, when the file system refuses every try.
 * @throws java.io.IOException when a move fails for another reason, which is not tried again.
 */
internal fun moveOverRetrying(replacement: Path, target: Path, move: (Path, Path) -> Unit = ::moveOver) {
	repeat(MOVE_ATTEMPTS - 1) { refused ->
		try {
			return move(replacement, target)
		} catch (_: FileSystemException) {
			Thread.sleep(FIRST_MOVE_RETRY_MILLIS shl refused)
		}
	}
	move(replacement, target)
}
