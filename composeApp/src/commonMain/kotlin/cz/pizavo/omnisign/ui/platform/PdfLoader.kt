package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.readBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads a [PlatformFile] and converts it into a [PdfDocumentInfo] ready for the viewer.
 *
 * This suspending function is the single source of truth for loading a PDF from any
 * source (file picker or programmatic open). It reads the raw bytes, which FileKit does
 * away from the calling thread on the desktop, delegates page-count extraction to the
 * platform-specific [getPdfPageCount] on [Dispatchers.Default], so that parsing a large
 * document never holds up the UI thread that opens it, and returns a fully populated
 * [PdfDocumentInfo].
 *
 * @param file The platform file to read.
 * @return A [PdfDocumentInfo] containing the file name, raw bytes, and page count.
 */
suspend fun loadPdfFromPlatformFile(file: PlatformFile): PdfDocumentInfo {
    val bytes = file.readBytes()
    val pageCount = withContext(Dispatchers.Default) { getPdfPageCount(bytes) }
    return PdfDocumentInfo(
        name = file.name,
        data = bytes,
        pageCount = pageCount,
        filePath = platformFilePath(file),
    )
}

