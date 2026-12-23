package cz.pizavo.omnisign.ui.model

/**
 * UI state for the PDF viewer.
 *
 * @property document Currently loaded PDF document, or `null` when no document is open.
 * @property currentPage Zero-based index of the currently displayed page.
 * @property zoomLevel User-controlled zoom multiplier applied to the page width.
 *   `1.0` means 100 %; valid range is [MIN_ZOOM]..[MAX_ZOOM].
 */
data class PdfViewerState(
    val document: PdfDocumentInfo? = null,
    val currentPage: Int = 0,
    val zoomLevel: Float = DEFAULT_ZOOM,
) {
    companion object {
        /** Minimum allowed zoom multiplier (25 %). */
        const val MIN_ZOOM: Float = 0.25f

        /** Maximum allowed zoom multiplier (400 %). */
        const val MAX_ZOOM: Float = 4.0f

        /** Default zoom multiplier (100 %). */
        const val DEFAULT_ZOOM: Float = 1.0f

        /** Increment / decrement step for a single zoom action. */
        const val ZOOM_STEP: Float = 0.25f
    }
}


