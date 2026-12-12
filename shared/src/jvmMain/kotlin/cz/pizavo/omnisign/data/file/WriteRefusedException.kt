package cz.pizavo.omnisign.data.file

import java.nio.file.FileSystemException
import java.nio.file.Path

/**
 * A refusal of [replaceFileContents] to write [file] for a reason of its own rather than one the file system gave:
 * [refusal]. Its [reason] is that refusal in English, as the CLI reports it; an app that speaks the user's language
 * words it from [refusal] instead.
 *
 * @param file The file that was not written.
 * @property refusal Why the file was not written.
 */
class WriteRefusedException(file: Path, val refusal: Refusal) : FileSystemException("$file", null, refusal.reason) {

	/**
	 * Why [replaceFileContents] refused to write a file.
	 *
	 * @property reason The refusal in English.
	 */
	enum class Refusal(val reason: String) {

		/** The path names a directory. */
		DIRECTORY("it is a directory"),

		/** The file may not be written to, as a read-only file may not. */
		READ_ONLY("it is read-only"),

		/** The path is a loop of symbolic links, or a chain of more links than [replaceFileContents] follows. */
		LINK_LOOP("it is a loop of symbolic links, or a chain of too many"),
	}
}
