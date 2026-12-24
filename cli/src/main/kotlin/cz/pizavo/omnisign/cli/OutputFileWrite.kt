package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.data.file.IncompleteWriteException
import cz.pizavo.omnisign.data.file.replaceFileContents
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** What a command that could not write its result says of a file it left as it was, after the reason. */
internal const val NOTHING_WRITTEN: String = "Nothing was written there, and a file that was there is unchanged."

/** What a command says of a file it was writing in place when the write failed, after the reason. */
private const val PARTLY_WRITTEN: String = "It was being written in place, so what is there now may be incomplete."

/**
 * Write [bytes], the result of the command, to the file at [path] ([replaceFileContents]), or, when they cannot be
 * written, end the command with status 1 after saying why and what became of the file there ([whatWasLeft]): as the
 * JSON document [jsonFailure] makes of the error when the command runs with `--json` ([json]), and on stderr
 * otherwise.
 *
 * @param path The file the result goes to.
 * @param bytes The complete result.
 * @param json Whether the command runs with `--json`.
 * @param jsonFailure Encodes the error as the JSON result of the command, or `null` for a command without one.
 * @throws ProgramResult with status 1, after saying why, when the bytes cannot be written.
 */
fun CliktCommand.writeOutputFile(
	path: Path,
	bytes: ByteArray,
	json: Boolean = false,
	jsonFailure: ((JsonError) -> String)? = null,
) {
	val error = writeFailureOf(path, bytes) ?: return
	if (json && jsonFailure != null) echo(jsonFailure(error)) else echoWriteFailure(error)
	throw ProgramResult(1)
}

/**
 * Write [bytes] to the file at [path] ([replaceFileContents]).
 *
 * @return `null` once they are written, or, when they cannot be, why, with what became of the file there
 *   ([whatWasLeft]) as the details.
 */
internal fun writeFailureOf(path: Path, bytes: ByteArray): JsonError? =
	try {
		replaceFileContents(path, bytes)
		null
	} catch (e: IOException) {
		e.writeFailure(path)
	}

/**
 * The error that reports this failure to write the file at [path]: why it could not be written ([failureReason]),
 * with what became of the file there ([whatWasLeft]) as the details.
 */
internal fun IOException.writeFailure(path: Path): JsonError =
	JsonError(message = "Could not write $path: ${failureReason()}", details = whatWasLeft())

/**
 * Say on stderr why a file could not be written, and what became of the file there, as [error] words it.
 */
internal fun CliktCommand.echoWriteFailure(error: JsonError) {
	echo("❌ ${error.message}", err = true)
	echo(error.details, err = true)
}

/**
 * Why a write failed, for the message that reports it: the reason the file system gave, or, for a failure it
 * gives none for, what the type of the exception tells.
 *
 * @return The reason, to follow the path of the file in a message.
 */
internal fun IOException.failureReason(): String {
	if (this is IncompleteWriteException) return failure.failureReason()
	(this as? FileSystemException)?.reason?.let { return it }
	return when (this) {
		is AccessDeniedException -> "access was denied: the account may not write there, or a program has it open"
		is NoSuchFileException -> "$file does not exist"
		is FileAlreadyExistsException -> "$file is not a directory"
		is FileSystemException -> "the file system refused to change $file"
		else -> message ?: "an input or output error occurred"
	}
}

/**
 * What a command that could not write its result says of the file it was to write, after the reason: that it is as
 * it was, or, when a write in place failed part way ([IncompleteWriteException]), that it may be incomplete.
 */
internal fun IOException.whatWasLeft(): String =
	if (this is IncompleteWriteException) PARTLY_WRITTEN else NOTHING_WRITTEN
