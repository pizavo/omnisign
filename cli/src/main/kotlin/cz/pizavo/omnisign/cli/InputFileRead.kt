package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import java.nio.file.FileSystemException
import kotlin.io.path.Path
import kotlin.io.path.readBytes

/**
 * The contents of the file the user named as [file], or, when it cannot be read, the end of the command with status 1
 * after a line on stderr that names the file as the user did and says why ([readFailureReason]).
 *
 * An option that checks that its file is readable does not spare a command this: by the time the command reads the
 * file it may be gone, refused or, for one kept in the cloud, not to be had.
 *
 * @throws ProgramResult with status 1, after saying why, when the file cannot be read.
 */
internal fun CliktCommand.readInputFile(file: String): ByteArray =
	runCatching { Path(file).readBytes() }.getOrElse { failure ->
		echo("❌ Cannot read file '$file': ${readFailureReason(failure)}", err = true)
		throw ProgramResult(1)
	}

/**
 * Why a file could not be read, to follow its name in a message: the reason of a [FileSystemException], whose message
 * would repeat the name and may hold nothing else ([withReason]), and the message of any other [failure].
 */
internal fun readFailureReason(failure: Throwable): String =
	if (failure is FileSystemException) failure.withReason().reason ?: "the file system gave no reason"
	else failure.message ?: "an input or output error occurred"
