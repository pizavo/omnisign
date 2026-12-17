package cz.pizavo.omnisign.data.file

import java.io.IOException
import java.nio.file.Path

/**
 * Signals that [replaceFileContentsIfUnchanged] left a file as it was because it no longer held the contents the caller
 * expected it to, as when another program saved it after the caller read it, moved it away or deleted it, or because
 * it could not be read to confirm that it did.
 *
 * @param file The file that was not written.
 */
class ContentsChangedException(file: Path) :
	IOException("$file no longer holds what it held when it was read, or cannot be read to tell")
