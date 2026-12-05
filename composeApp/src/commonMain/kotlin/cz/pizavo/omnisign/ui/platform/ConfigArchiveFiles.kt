package cz.pizavo.omnisign.ui.platform

/**
 * Open a native save dialog and write the configuration export [bytes] to the chosen file; on the
 * web, hand them to a browser download. A dialog, write or download that fails is reported as
 * [SaveOutcome.Failed], never thrown.
 *
 * @param bytes The ZIP archive bytes to write.
 * @param suggestedName Default file name (without extension) offered in the dialog.
 * @return [SaveOutcome.Saved] with the chosen path, [SaveOutcome.SavedNameUnknown] for a browser
 *   download, [SaveOutcome.Cancelled] when the user dismissed the dialog, or [SaveOutcome.Failed].
 */
expect suspend fun exportConfigArchive(bytes: ByteArray, suggestedName: String): SaveOutcome

/**
 * Open a native open dialog for a ZIP configuration archive and read the chosen file. A dialog or
 * read that fails is reported as [ReadOutcome.Failed], never thrown.
 *
 * @return [ReadOutcome.Read] with the archive's bytes, [ReadOutcome.Cancelled] when the user
 *   dismissed the dialog or the platform has no file-system backend (web), or [ReadOutcome.Failed].
 */
expect suspend fun importConfigArchive(): ReadOutcome
