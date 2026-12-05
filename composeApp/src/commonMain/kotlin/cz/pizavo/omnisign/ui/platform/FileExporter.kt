package cz.pizavo.omnisign.ui.platform

/**
 * Opens a platform file-saver dialog and writes the given text to the chosen location.
 *
 * On JVM this goes through the native save dialog of [saveDocument]. On Wasm/JS it hands the text
 * to a browser download. A dialog, write or download that fails is reported as
 * [SaveOutcome.Failed], never thrown.
 *
 * @param text The text content to save.
 * @param suggestedName Default filename (without extension) suggested in the dialog.
 * @param extension File extension (e.g. `"txt"`).
 * @return How the save ended.
 */
expect suspend fun exportTextToFile(text: String, suggestedName: String, extension: String): SaveOutcome
