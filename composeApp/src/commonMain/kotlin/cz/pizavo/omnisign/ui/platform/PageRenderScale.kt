package cz.pizavo.omnisign.ui.platform

import kotlin.math.sqrt

/**
 * The most pixels a rendered page may have, 32 million: about 128 MB in 32-bit colour.
 */
internal const val MAX_PAGE_PIXELS: Long = 32_000_000L

/**
 * The longest side a rendered page may have, in pixels.
 */
internal const val MAX_PAGE_SIDE: Int = 16_384

/**
 * Returns the factor by which a page of [pageWidth] by [pageHeight] points is rendered to come out [widthPx] pixels
 * wide, where 1 renders it at 72 DPI.
 *
 * The factor follows the width the page is shown at, not its size on paper, so an A0 drawing shown 900 pixels wide is
 * rendered 900 pixels wide, as an A4 page is. Where that would give a bitmap of more than [MAX_PAGE_PIXELS] pixels or
 * with a side longer than [MAX_PAGE_SIDE], the factor is lowered to fit, so that a large page shown at a high zoom
 * cannot run the application out of memory; the viewer then stretches the smaller bitmap. A page without area, or a
 * width that is not positive, renders at 1.
 *
 * @param widthPx The width, in pixels, the page is shown at.
 * @param pageWidth The page's width in points, as shown: its crop box turned by its rotation.
 * @param pageHeight The page's height in points, as shown.
 * @return The render scale, in multiples of 72 DPI.
 */
internal fun pageRenderScale(widthPx: Int, pageWidth: Float, pageHeight: Float): Float {
	val hasArea = pageWidth > 0f && pageHeight > 0f && pageWidth.isFinite() && pageHeight.isFinite()
	if (widthPx <= 0 || !hasArea) return 1f
	val shown = widthPx / pageWidth
	val withinPixels = sqrt(MAX_PAGE_PIXELS / (pageWidth.toDouble() * pageHeight)).toFloat()
	val withinSide = MAX_PAGE_SIDE / maxOf(pageWidth, pageHeight)
	return minOf(shown, withinPixels, withinSide)
}
