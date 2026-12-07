package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.json.JsonError
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isDirectory
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.isWritable
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.setPosixFilePermissions
import kotlin.random.Random

/** The most symbolic links [replaceFileContents] follows from the path it is given to the file it replaces. */
private const val MAX_SYMBOLIC_LINKS: Int = 40

/** What a command that could not write its result says of the file it was to write, after the reason. */
private const val NOTHING_WRITTEN: String = "Nothing was written there, and a file that was there is unchanged."

/**
 * Write [bytes], the result of the command, to the file at [path] ([replaceFileContents]), or, when they cannot be
 * written, end the command with status 1 after saying why and that the file there is unchanged: as the JSON
 * document [jsonFailure] makes of the error when the command runs with `--json` ([json]), and on stderr otherwise.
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
	try {
		replaceFileContents(path, bytes)
	} catch (e: IOException) {
		val error = JsonError(message = "Could not write $path: ${e.failureReason()}", details = NOTHING_WRITTEN)
		if (json && jsonFailure != null) {
			echo(jsonFailure(error))
		} else {
			echo("❌ ${error.message}", err = true)
			echo(NOTHING_WRITTEN, err = true)
		}
		throw ProgramResult(1)
	}
}

/**
 * Replace the contents of the file at [path] with [bytes] in one step, creating the directories it needs.
 *
 * The bytes are written and forced to disk in a new file beside the file they replace, and then moved over it,
 * atomically where the file system supports that, so the file is never truncated in place: when the write fails
 * part way, on a full disk for example, or Windows refuses to replace a file another program holds open, the file
 * keeps its contents, and a reader sees either them or [bytes]. That matters most when a command writes its result
 * over its input, which may be the only copy of a signed document. The new file shares the directory so that the
 * move stays on one file system, and is removed again when a step fails.
 *
 * The file ends up much as a write in place would leave it: a directory or a file that cannot be written to is
 * refused, a replaced file keeps its POSIX permissions, and a new one gets those the system gives a new file. A
 * replaced file then belongs, as a new file does, to the account that wrote it. When [path] is a symbolic link,
 * the file its chain of links ends at is replaced, and the links are kept.
 *
 * @param path The file to replace or create.
 * @param bytes The complete new contents.
 * @throws IOException when the bytes cannot be written or moved into place, the file at [path] then left as it
 *   was.
 */
internal fun replaceFileContents(path: Path, bytes: ByteArray) {
	val target = followLinks(path.toAbsolutePath())
	val directory = target.parent?.takeUnless { target.isDirectory() }
		?: throw FileSystemException("$path", null, "it is a directory")
	if (target.exists() && !target.isWritable()) throw FileSystemException("$path", null, "it is read-only")
	target.createParentDirectories()
	val tempFile = directory.resolve(".${target.name}.${Random.nextLong().toULong().toString(16)}.tmp")
	try {
		FileChannel.open(tempFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
			val buffer = ByteBuffer.wrap(bytes)
			while (buffer.hasRemaining()) {
				channel.write(buffer)
			}
			channel.force(true)
		}
		copyPermissions(from = target, to = tempFile)
		try {
			tempFile.moveTo(target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		} catch (_: AtomicMoveNotSupportedException) {
			tempFile.moveTo(target, StandardCopyOption.REPLACE_EXISTING)
		}
	} finally {
		tempFile.deleteIfExists()
	}
}

/**
 * The file a write to [path] replaces: [path] itself, or the file its chain of symbolic links ends at, which may
 * not exist yet.
 *
 * @throws FileSystemException when the chain is longer than [MAX_SYMBOLIC_LINKS], as a loop of links makes it.
 */
private fun followLinks(path: Path): Path {
	var target = path
	var links = 0
	while (target.isSymbolicLink()) {
		if (++links > MAX_SYMBOLIC_LINKS) {
			throw FileSystemException("$path", null, "it is a loop of symbolic links, or a chain of too many")
		}
		target = target.resolveSibling(target.readSymbolicLink())
	}
	return target
}

/**
 * Give [to] the POSIX permissions of [from], so that a file replaced by [to] keeps its own. Nothing changes on a
 * file system without POSIX permissions, or when there is no file at [from], whose place [to] then takes with the
 * permissions the system gave it as a new file.
 */
private fun copyPermissions(from: Path, to: Path) {
	val permissions = try {
		from.getPosixFilePermissions()
	} catch (_: UnsupportedOperationException) {
		return
	} catch (_: NoSuchFileException) {
		return
	}
	to.setPosixFilePermissions(permissions)
}

/**
 * Why a write failed, for the message that reports it: the reason the file system gave, or, for a failure it
 * gives none for, what the type of the exception tells.
 *
 * @return The reason, to follow the path of the file in a message.
 */
internal fun IOException.failureReason(): String {
	(this as? FileSystemException)?.reason?.let { return it }
	return when (this) {
		is AccessDeniedException -> "access was denied: the account may not write there, or a program has it open"
		is NoSuchFileException -> "$file does not exist"
		is FileAlreadyExistsException -> "$file is not a directory"
		is FileSystemException -> "the file system refused to change $file"
		else -> message ?: "an input or output error occurred"
	}
}
