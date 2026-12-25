package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.json.JsonError
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.readBytes

/**
 * The contents of the document at [path], which the command's option has found to be a readable file, or, when it
 * cannot be read, the end of the command with status 1 after naming it and saying why ([readFailureReason]). By now
 * the document may be gone or refused, as a password prompt can lie in between.
 *
 * @param path The document the command works on.
 * @param json Whether the command runs with `--json`; the error is then printed as [jsonFailure] encodes it, and on
 *   stderr otherwise.
 * @param jsonFailure Encodes the error as the JSON result of the command.
 * @throws ProgramResult with status 1, after saying why, when the document cannot be read.
 */
internal fun CliktCommand.readDocument(path: Path, json: Boolean, jsonFailure: (JsonError) -> String): ByteArray =
	runCatching { path.readBytes() }.getOrElse { failure ->
		val message = "Cannot read file '$path': ${readFailureReason(failure)}"
		if (json) echo(jsonFailure(JsonError(message = message))) else echo("❌ $message", err = true)
		throw ProgramResult(1)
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
