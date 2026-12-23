package cz.pizavo.omnisign.cli

import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.readBytes

/**
 * Read the document at this path, which the command's option has found to be a readable file. By now it may be gone
 * or refused, as a password prompt can lie in between; the command then ends with the message of the exception,
 * which names the path and the reason ([withReason]).
 *
 * @return The contents of the document.
 * @throws java.io.IOException when the document cannot be read.
 */
internal fun Path.readDocument(): ByteArray =
	try {
		readBytes()
	} catch (e: FileSystemException) {
		throw e.withReason()
	}

/**
 * This exception with a reason in its message. The file system gives none for a missing file and for a refused
 * access, whose messages are the path alone: for these two it is an exception that gives the reason in the words
 * Linux and macOS have for it, caused by this one.
 */
internal fun FileSystemException.withReason(): FileSystemException {
	val words = when {
		reason != null -> return this
		this is NoSuchFileException -> "No such file or directory"
		this is AccessDeniedException -> "Permission denied"
		else -> return this
	}
	return FileSystemException(file, otherFile, words).also { it.initCause(this) }
}
