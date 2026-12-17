package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * JVM implementation of [loadPdfFromPath] backed by [java.io.File] and Apache PDFBox.
 *
 * The read and the parse run on [Dispatchers.IO], so that a large document on a slow stick or share never holds up
 * the thread that asked for it, as the UI thread does. A file that is not there, or that cannot be read or parsed, as
 * when another program holds it locked for a moment after it was written, gives `null` and a warning in the log, so
 * that the caller can fall back to the document it holds; the cancellation of the caller reaches it as it would
 * without the load.
 */
actual suspend fun loadPdfFromPath(filePath: String): PdfDocumentInfo? = withContext(Dispatchers.IO) {
	try {
		val file = File(filePath)
		val bytes = file.readBytes()
		PdfDocumentInfo(
			name = file.name,
			data = bytes,
			pageCount = getPdfPageCount(bytes),
			filePath = filePath,
		)
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		logger.warn(e) { "Reading the document back from disk failed" }
		null
	}
}
