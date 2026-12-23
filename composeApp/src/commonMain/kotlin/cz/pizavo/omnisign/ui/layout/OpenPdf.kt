package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Loads [file] through [load] and hands the document to [show], or hands [file] to [reportFailure] when it cannot be
 * loaded.
 *
 * An open cancelled while it loads, because a newer request replaced it or its caller went away, does neither, even
 * when the load ran to the end, and the cancellation goes on to the caller. So a superseded open is not reported as
 * a failure, and a caller that takes its request once the document is shown does not take it.
 *
 * An open that ends after a newer load has started in [order] does neither as well, but returns to its caller: the
 * user has asked for another document since, and this one is not opened any more.
 *
 * @param file The document to open.
 * @param order The order of all loads into the viewer, this one among them.
 * @param load Reads [file] into a [PdfDocumentInfo].
 * @param show Puts the loaded document in front of the user.
 * @param reportFailure Tells the user that [file] could not be opened.
 */
suspend fun openPdf(
	file: PlatformFile,
	order: DocumentLoadOrder,
	load: suspend (PlatformFile) -> PdfDocumentInfo,
	show: (PdfDocumentInfo) -> Unit,
	reportFailure: (PlatformFile) -> Unit,
) {
	val isNewest = order.start()
	val loaded = runCatching { load(file) }
	currentCoroutineContext().ensureActive()
	if (!isNewest()) return
	loaded.fold(onSuccess = show, onFailure = { reportFailure(file) })
}
