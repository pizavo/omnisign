package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.khronos.webgl.get

private val logger = KotlinLogging.logger {}

/**
 * Wasm/JS implementation of [rememberPdfPageBitmap] backed by the
 * [MuPdfShim] JavaScript binding around the
 * [`mupdf`](https://www.npmjs.com/package/mupdf) WebAssembly engine.
 *
 * Mirrors the JVM/PDFBox actual: the requested page is rendered off the main
 * thread via [Dispatchers.Default], kept until the document or the page changes
 * (the render at a new width replaces it once it is done), and decoded through
 * Skia (`Image.makeFromEncoded`) to a Compose [ImageBitmap]. A render that
 * throws is logged and gives [PdfPageBitmap.Failed].
 * MuPDF's pixel data round-trips as PNG bytes — the same encoding the JVM
 * path uses — so the Skia decode step is identical across platforms.
 */
@Composable
actual fun rememberPdfPageBitmap(
    pdfData: ByteArray,
    pageIndex: Int,
    widthPx: Int,
): PdfPageBitmap {
    var page by remember(pdfData, pageIndex) { mutableStateOf<PdfPageBitmap>(PdfPageBitmap.Rendering) }

    LaunchedEffect(pdfData, pageIndex, widthPx) {
        val rendered = runCatching {
            withContext(Dispatchers.Default) { renderPage(pdfData, pageIndex, widthPx) }
        }
        ensureActive()
        page = rendered.fold(
            onSuccess = { PdfPageBitmap.Rendered(it) },
            onFailure = { failure ->
                logger.warn(failure) { "Could not render a page of the PDF document" }
                PdfPageBitmap.Failed
            },
        )
    }

    return page
}

/**
 * Renders page [pageIndex] of [pdfData] at the scale [pageRenderScale] gives for a page
 * [widthPx] pixels wide, measuring the page as MuPDF renders it: its crop box, turned by
 * its rotation.
 *
 * @param pdfData Raw bytes of the PDF document.
 * @param pageIndex Zero-based page index to render.
 * @param widthPx The width, in pixels, the page is shown at.
 * @return The rendered page.
 */
private fun renderPage(pdfData: ByteArray, pageIndex: Int, widthPx: Int): ImageBitmap {
    val bytes = pdfData.toUint8Array()
    val size = MuPdfShim.getPageSize(bytes, pageIndex)
    val scale = pageRenderScale(widthPx, pageWidth = size[0].toFloat(), pageHeight = size[1].toFloat())
    val png = MuPdfShim.renderPagePng(bytes = bytes, pageIndex = pageIndex, scale = scale.toDouble()).toByteArray()
    return org.jetbrains.skia.Image.makeFromEncoded(png).toComposeImageBitmap()
}
