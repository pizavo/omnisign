package cz.pizavo.omnisign.ui.platform

/**
 * Outcome of reading a file the user chooses in an open dialog, such as the configuration archive
 * [importConfigArchive] reads.
 */
sealed interface ReadOutcome {

	/**
	 * The chosen file was read.
	 *
	 * @property bytes The file's content.
	 */
	class Read(val bytes: ByteArray) : ReadOutcome

	/** The user dismissed the dialog, or the platform has no file to read; nothing was read. */
	data object Cancelled : ReadOutcome

	/**
	 * The dialog or the read failed.
	 *
	 * @property reason Short human-readable failure description.
	 */
	data class Failed(val reason: String) : ReadOutcome
}
