package cz.pizavo.omnisign.data.file

import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists

/**
 * Put a new file that holds [bytes] in the place of [copy], the cached copy of something that can be fetched again,
 * in one step or not at all, creating the directory it needs.
 *
 * [replaceFileContents] writes into the old file where a new one cannot have its owner, permissions or other names,
 * which a document must keep. A cached copy has nothing of that kind to keep, but has to be whole at any time, so it is
 * never written into: the new file has the permissions the system gives a new file, and when it cannot take the
 * place of [copy], that stays as it was. Whoever reads the copy meanwhile finds what it held or [bytes], also when two
 * programs replace it at once, of which the later one wins.
 *
 * @param copy The file to replace or create. Of a symbolic link, the link itself is replaced.
 * @param bytes The complete contents of the new file, which are forced to disk before it takes its place.
 * @param move Moves the new file into its place, as [moveOverRetrying] does; specs pass one that is refused.
 * @throws java.io.IOException when the new file cannot be written or moved, [copy] then left as it was.
 */
internal fun replaceCachedCopy(
	copy: Path,
	bytes: ByteArray,
	move: (Path, Path) -> Unit = { replacement, target -> moveOverRetrying(replacement, target) },
) {
	copy.createParentDirectories()
	val replacement = checkNotNull(copy.newReplacement(replacing = false))
	try {
		FileChannel.open(replacement, StandardOpenOption.WRITE).use { it.writeFully(bytes, sync = true) }
		move(replacement, copy)
	} finally {
		replacement.deleteIfExists()
	}
}
