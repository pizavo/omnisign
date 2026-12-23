package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
 * [`mupdf`](https://www.npmjs.com/package/mupdf) WebAssembly engine:
 * [rememberRenderedPage] with [renderPage].
 */
@Composable
actual fun rememberPdfPageBitmap(
    pdfData: ByteArray,
    pageIndex: Int,
    widthPx: Int,
): PdfPageBitmap = rememberRenderedPage(pdfData, pageIndex, widthPx, ::renderPage)

/**
 * Renders page [pageIndex] of [pdfData] [widthPx] pixels wide with [render], and keeps the result until the
 * document or the page changes; the render at a new width replaces it once it is done. A render that throws
 * is logged and gives [PdfPageBitmap.Failed].
 *
 * Unlike the JVM, the browser runs the whole app on one thread, [Dispatchers.Default] included: during a
 * render the app neither draws nor answers input, and no newer page or width can cut the render short. It
 * therefore starts only with the next frame. By then the browser has shown the current frame and handed over
 * the input that was waiting, and where that input asked for another page or width, this render is cancelled
 * before it has begun. So the zoom steps and page changes that pile up behind a slow render are not all
 * rendered in turn, only the last of them.
 *
 * @param pdfData Raw bytes of the PDF document.
 * @param pageIndex Zero-based page index to render.
 * @param widthPx The width, in pixels, the page is shown at.
 * @param render Renders page [pageIndex] of [pdfData] [widthPx] pixels wide, as [renderPage] does.
 * @return The page as rendered so far.
 */
@Composable
internal fun rememberRenderedPage(
    pdfData: ByteArray,
    pageIndex: Int,
    widthPx: Int,
    render: (pdfData: ByteArray, pageIndex: Int, widthPx: Int) -> ImageBitmap,
): PdfPageBitmap {
    var page by remember(pdfData, pageIndex) { mutableStateOf<PdfPageBitmap>(PdfPageBitmap.Rendering) }

    LaunchedEffect(pdfData, pageIndex, widthPx) {
        withFrameNanos { }
        val rendered = runCatching {
            withContext(Dispatchers.Default) { render(pdfData, pageIndex, widthPx) }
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
 * its rotation. MuPDF hands the page over as a PNG, which Skia decodes.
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
