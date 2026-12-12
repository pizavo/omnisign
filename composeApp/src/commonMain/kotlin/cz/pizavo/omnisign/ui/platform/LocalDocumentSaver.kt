package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * How the shell saves the document the Sign or the Timestamp dialog produced: given its bytes, the file-name stem
 * to suggest, the extension and the directory to start in, as [saveDocument] takes them, it reports a
 * [SaveOutcome].
 *
 * It is [saveDocument], which asks the user where to save the document, unless a spec provides a function that
 * saves it without a native dialog, so that the spec can follow the document from the dialog back into the viewer.
 */
val LocalDocumentSaver = staticCompositionLocalOf<suspend (ByteArray, String, String, String?) -> SaveOutcome> {
	::saveDocument
}
