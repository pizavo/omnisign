package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.Composable

/**
 * Renders a single page of a PDF document and remembers the result.
 *
 * The page is rendered asynchronously, [widthPx] pixels wide: the width it is shown at, so that its bitmap
 * follows what is shown rather than the page's size on paper, within the limits [pageRenderScale] sets for
 * large pages. The function returns [PdfPageBitmap.Rendering] while the first bitmap of a page is prepared,
 * [PdfPageBitmap.Rendered] once it is ready, and [PdfPageBitmap.Failed] when the page cannot be rendered,
 * rather than throwing.
 *
 * A new render is triggered whenever [pdfData], [pageIndex], or [widthPx] change. When only [widthPx]
 * changes, the bitmap of the previous width is returned until the new one is ready, so a zoom step neither
 * blanks the page nor resets a view scrolled over it.
 *
 * @param pdfData Raw bytes of the PDF document.
 * @param pageIndex Zero-based page index to render.
 * @param widthPx The width, in pixels, the page is shown at.
 * @return The page's bitmap, or what keeps it from being shown.
 */
@Composable
expect fun rememberPdfPageBitmap(
    pdfData: ByteArray,
    pageIndex: Int,
    widthPx: Int,
): PdfPageBitmap
