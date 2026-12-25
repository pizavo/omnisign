package cz.pizavo.omnisign.data.repository

import org.apache.pdfbox.pdmodel.PDPage

/**
 * A page of a PDF as programs show it: cut to its crop box, and turned as its rotation says.
 *
 * DSS counts the position of a visible signature from the top-left corner of the whole page, the media box, once that
 * is turned. The corner that is seen lies [offsetX] to the right of that one and [offsetY] below it.
 */
internal class ShownPage(page: PDPage) {

	private val whole = page.mediaBox
	private val shown = page.cropBox.takeIf { it.width > 0 && it.height > 0 } ?: whole
	private val rotation = page.rotation

	/** Whether the page is turned by 90 or 270 degrees, so that its width is shown as its height. */
	val isOnItsSide: Boolean = rotation == 90 || rotation == 270

	/** How wide the page is as it is shown. */
	val width: Float = if (isOnItsSide) shown.height else shown.width

	/** How high the page is as it is shown. */
	val height: Float = if (isOnItsSide) shown.width else shown.height

	/** How far the left edge that is shown lies from that of the whole page, turned alike. */
	val offsetX: Float = when (rotation) {
		90 -> shown.lowerLeftY - whole.lowerLeftY
		180 -> whole.upperRightX - shown.upperRightX
		270 -> whole.upperRightY - shown.upperRightY
		else -> shown.lowerLeftX - whole.lowerLeftX
	}

	/** How far the top edge that is shown lies below that of the whole page, turned alike. */
	val offsetY: Float = when (rotation) {
		90 -> shown.lowerLeftX - whole.lowerLeftX
		180 -> shown.lowerLeftY - whole.lowerLeftY
		270 -> whole.upperRightX - shown.upperRightX
		else -> whole.upperRightY - shown.upperRightY
	}
}
