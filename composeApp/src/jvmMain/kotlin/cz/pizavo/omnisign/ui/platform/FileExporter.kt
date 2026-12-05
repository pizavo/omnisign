package cz.pizavo.omnisign.ui.platform

/**
 * JVM implementation — opens a native save-file dialog and writes the text to the chosen
 * destination through [saveDocument], which reports a dialog or write that fails as
 * [SaveOutcome.Failed].
 */
actual suspend fun exportTextToFile(text: String, suggestedName: String, extension: String): SaveOutcome =
    saveDocument(text.encodeToByteArray(), suggestedName, extension, initialDirectory = null)
