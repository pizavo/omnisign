package cz.pizavo.omnisign.cli

import java.nio.file.InvalidPathException
import kotlin.io.path.Path
import kotlin.io.path.exists

/**
 * Whether a file or directory exists at [path], a path as the configuration holds it. An empty path, which
 * [Path] would take for the current directory, and one the file system cannot take, such as one with a
 * character Windows refuses in a file name, name nothing that exists, so that a command that lists such a
 * path reports it as missing rather than failing.
 *
 * @param path The path to look at.
 * @return `true` when a file or directory exists there.
 */
internal fun fileExistsAt(path: String): Boolean =
	path.isNotEmpty() && try {
		Path(path).exists()
	} catch (_: InvalidPathException) {
		false
	}
