package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.ui.model.PdfDocumentInfo

/**
 * Loads a document that the Sign or the Timestamp dialog has just produced and hands it to [show].
 *
 * Prefers reading the written file at [filePath] (desktop); when that yields `null` — the web target,
 * which has no filesystem path, or a desktop file that cannot be read or parsed, as when another
 * program holds it locked for a moment after the save — it falls back to [fallbackDoc], the in-memory
 * bytes the ViewModel rebuilt after the save. Shows nothing when neither source is available, or when a newer load
 * has started in [order] meanwhile: the document is saved by then, and the user has asked for another one.
 *
 * @param filePath Destination the document was written to (a bare file name on web).
 * @param fallbackDoc In-memory document to use when [filePath] cannot be read; `null` to skip.
 * @param order The order of all loads into the viewer, this one among them.
 * @param load Reads the file at a path, or returns `null` when it cannot.
 * @param show Puts the loaded document in front of the user.
 */
suspend fun reloadPdf(
	filePath: String,
	fallbackDoc: PdfDocumentInfo?,
	order: DocumentLoadOrder,
	load: suspend (String) -> PdfDocumentInfo?,
	show: (PdfDocumentInfo) -> Unit,
) {
	val isNewest = order.start()
	val document = load(filePath) ?: fallbackDoc ?: return
	if (isNewest()) show(document)
}
