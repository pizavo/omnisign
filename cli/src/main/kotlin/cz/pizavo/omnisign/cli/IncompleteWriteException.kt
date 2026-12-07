package cz.pizavo.omnisign.cli

import java.io.IOException
import java.nio.file.Path

/**
 * Signals that a write in place failed after it had cut away what the file held, so that the file may now hold only
 * part of the new contents, or none.
 *
 * @param file The file that was being written.
 * @property failure Why the write failed.
 */
internal class IncompleteWriteException(file: Path, val failure: IOException) :
	IOException("The write in place of $file failed part way: ${failure.message}", failure)
