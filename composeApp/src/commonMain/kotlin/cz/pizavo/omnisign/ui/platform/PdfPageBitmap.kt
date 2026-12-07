package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.graphics.ImageBitmap

/**
 * What [rememberPdfPageBitmap] holds for a page: no bitmap yet, a rendered one, or the failure to render one.
 */
sealed interface PdfPageBitmap {

	/**
	 * The page's first bitmap is still being rendered.
	 */
	data object Rendering : PdfPageBitmap

	/**
	 * A rendered bitmap of the page.
	 *
	 * @property bitmap The page, as wide as it is shown, or narrower where [pageRenderScale] holds a large page to its
	 *   pixel limits.
	 */
	data class Rendered(val bitmap: ImageBitmap) : PdfPageBitmap

	/**
	 * The page could not be rendered: the document could not be read, or the render failed or ran out of memory.
	 */
	data object Failed : PdfPageBitmap
}
