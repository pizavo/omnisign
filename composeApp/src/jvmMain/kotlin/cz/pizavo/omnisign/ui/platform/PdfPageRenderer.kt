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
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.PDFRenderer
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.coroutines.CoroutineContext

private val logger = KotlinLogging.logger {}

/**
 * JVM desktop implementation of [rememberPdfPageBitmap] backed by Apache PDFBox: [rememberRenderedPage]
 * with [renderPage].
 */
@Composable
actual fun rememberPdfPageBitmap(
    pdfData: ByteArray,
    pageIndex: Int,
    widthPx: Int,
): PdfPageBitmap = rememberRenderedPage(pdfData, pageIndex, widthPx, ::renderPage)

/**
 * Renders page [pageIndex] of [pdfData] [widthPx] pixels wide with [render] in [renderContext], off the
 * main thread by default, and keeps the result until the document or the page changes; the render at a
 * new width replaces it once it is done. A render that throws, an [OutOfMemoryError] included, is logged
 * and gives [PdfPageBitmap.Failed], while a render cut short by a newer width, page or document gives
 * nothing, so it cannot replace the newer page.
 *
 * @param pdfData Raw bytes of the PDF document.
 * @param pageIndex Zero-based page index to render.
 * @param widthPx The width, in pixels, the page is shown at.
 * @param render Renders page [pageIndex] of [pdfData] [widthPx] pixels wide, as [renderPage] does.
 * @param renderContext The context [render] runs in, [Dispatchers.Default] unless a test runs it in its own.
 * @return The page as rendered so far.
 */
@Composable
internal fun rememberRenderedPage(
    pdfData: ByteArray,
    pageIndex: Int,
    widthPx: Int,
    render: suspend (pdfData: ByteArray, pageIndex: Int, widthPx: Int) -> ImageBitmap,
    renderContext: CoroutineContext = Dispatchers.Default,
): PdfPageBitmap {
    var page by remember(pdfData, pageIndex) { mutableStateOf<PdfPageBitmap>(PdfPageBitmap.Rendering) }

    LaunchedEffect(pdfData, pageIndex, widthPx) {
        val rendered = runCatching {
            withContext(renderContext) { render(pdfData, pageIndex, widthPx) }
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
 * [widthPx] pixels wide, measuring the page as PDFBox renders it: its crop box, turned
 * by its rotation.
 *
 * @param pdfData Raw bytes of the PDF document.
 * @param pageIndex Zero-based page index to render.
 * @param widthPx The width, in pixels, the page is shown at.
 * @return The rendered page.
 */
private fun renderPage(pdfData: ByteArray, pageIndex: Int, widthPx: Int): ImageBitmap =
    Loader.loadPDF(pdfData).use { document ->
        val page = document.getPage(pageIndex)
        val box = page.cropBox
        val turned = page.rotation % 180 != 0
        val scale = pageRenderScale(
            widthPx = widthPx,
            pageWidth = if (turned) box.height else box.width,
            pageHeight = if (turned) box.width else box.height,
        )
        val buffered = PDFRenderer(document).renderImage(pageIndex, scale)
        val stream = ByteArrayOutputStream()
        ImageIO.write(buffered, "PNG", stream)
        org.jetbrains.skia.Image.makeFromEncoded(stream.toByteArray()).toComposeImageBitmap()
    }
