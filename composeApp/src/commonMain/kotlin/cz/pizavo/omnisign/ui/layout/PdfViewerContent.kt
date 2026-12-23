package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.branding.PRODUCT_NAME
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.Surface
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.ui.branding.LocalOrganizationName
import cz.pizavo.omnisign.ui.branding.LocalServerOrganizationName
import cz.pizavo.omnisign.ui.branding.organizationChainLabel
import cz.pizavo.omnisign.ui.model.PdfViewerState
import cz.pizavo.omnisign.ui.platform.PdfPageBitmap
import cz.pizavo.omnisign.ui.platform.rememberPdfPageBitmap
import kotlin.math.roundToInt
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Base the maximum width of the rendered PDF page before any zoom is applied.
 *
 * At zoom 1× the page will not exceed this width, keeping it comfortable
 * even on ultra-wide or maximized windows. Higher zoom levels scale the cap
 * proportionally, allowing the user to pan horizontally when needed.
 */
private val BASE_MAX_WIDTH = 900.dp

/**
 * Space left between the page and either side of its [BASE_MAX_WIDTH] × [PdfViewerState.zoomLevel] slot.
 */
private val PAGE_HORIZONTAL_PADDING = 16.dp

/**
 * Returns the width, in pixels of a screen of [density], that the page fills at [zoomLevel]: its
 * [BASE_MAX_WIDTH] × [zoomLevel] slot less [PAGE_HORIZONTAL_PADDING] on either side.
 *
 * [PdfViewerContent] has the page rendered at this width, so its bitmap is as sharp as the screen shows it and
 * no larger, whatever the page's size on paper.
 *
 * @param zoomLevel The zoom multiplier, 1 for 100 %.
 * @param density The density of the screen the page is shown on.
 * @return The page's width in pixels.
 */
internal fun shownPageWidthPx(zoomLevel: Float, density: Density): Int =
    with(density) { (BASE_MAX_WIDTH * zoomLevel - PAGE_HORIZONTAL_PADDING * 2).roundToPx() }

/**
 * Main PDF viewer content rendered inside [IslandContentCard].
 *
 * When no document is loaded, a placeholder prompt is shown.
 * Otherwise, the current page is rendered as a scrollable image
 * with a navigation and zoom bar at the bottom.
 *
 * The page width is capped at [BASE_MAX_WIDTH] × [PdfViewerState.zoomLevel]
 * so the image never stretches uncontrollably on large screens. When the
 * zoomed width exceeds the available space, the view becomes horizontally
 * scrollable.
 *
 * The page is rendered at the width it fills on the screen ([shownPageWidthPx]),
 * so its bitmap follows what is shown, not the page's size on paper. A page that
 * cannot be rendered shows a message in its place, and so does a document without
 * pages, of which nothing is rendered and whose page buttons are disabled.
 *
 * @param state Current [PdfViewerState] from the view model.
 * @param onPreviousPage Callback to navigate to the previous page.
 * @param onNextPage Callback to navigate to the next page.
 * @param onZoomIn Callback to increase the zoom level.
 * @param onZoomOut Callback to decrease the zoom level.
 * @param onResetZoom Callback to reset the zoom level to 100 %.
 * @param modifier Optional [Modifier] applied to the root container.
 */
@Composable
fun PdfViewerContent(
    state: PdfViewerState,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onResetZoom: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val document = state.document

    if (document == null) {
        NoDocumentPlaceholder()
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        val page = if (document.pageCount > 0) {
            rememberPdfPageBitmap(
                pdfData = document.data,
                pageIndex = state.currentPage,
                widthPx = shownPageWidthPx(state.zoomLevel, LocalDensity.current),
            )
        } else null

        if (page is PdfPageBitmap.Rendered) {
            val verticalScrollState = rememberScrollState()
            val horizontalScrollState = rememberScrollState()
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(verticalScrollState)
                    .horizontalScroll(horizontalScrollState),
                contentAlignment = Alignment.TopCenter,
            ) {
                Surface(
                    modifier = Modifier
                        .widthIn(max = BASE_MAX_WIDTH * state.zoomLevel)
                        .padding(horizontal = PAGE_HORIZONTAL_PADDING, vertical = 8.dp),
                    shadowElevation = 4.dp,
                ) {
                    Image(
                        bitmap = page.bitmap,
                        contentDescription = stringResource(
                            Res.string.pdfviewer_page_of_description,
                            state.currentPage + 1,
                            document.pageCount,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        contentScale = ContentScale.FillWidth,
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(
                        when (page) {
                            null -> Res.string.pdfviewer_document_without_pages
                            PdfPageBitmap.Failed -> Res.string.pdfviewer_page_render_failed
                            else -> Res.string.pdfviewer_rendering_page
                        },
                    ),
                    style = LumoTheme.typography.body1,
                    color = LumoTheme.colors.textSecondary,
                )
            }
        }

        PdfNavigationBar(
            currentPage = state.currentPage,
            pageCount = document.pageCount,
            fileName = document.name,
            zoomLevel = state.zoomLevel,
            onPreviousPage = onPreviousPage,
            onNextPage = onNextPage,
            onZoomIn = onZoomIn,
            onZoomOut = onZoomOut,
            onResetZoom = onResetZoom,
        )
    }
}

/**
 * Placeholder shown when no PDF document has been opened yet.
 *
 * Under a provider's deploy-time branding it shows the de-duplicated provider chain (frontend deployer
 * from [LocalOrganizationName], server operator from [LocalServerOrganizationName]) with a fixed
 * `powered by OmniSign` mark above the open-a-file prompt; unbranded (desktop, or web with no provider
 * label) it is just the prompt.
 */
@Composable
private fun NoDocumentPlaceholder() {
    val organizationLabel = organizationChainLabel(LocalOrganizationName.current, LocalServerOrganizationName.current)
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (organizationLabel != null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = organizationLabel,
                        style = LumoTheme.typography.h1,
                        color = LumoTheme.colors.onBackground,
                    )
                    Text(
                        text = stringResource(Res.string.branding_powered_by, PRODUCT_NAME),
                        style = LumoTheme.typography.body2,
                        color = LumoTheme.colors.textSecondary,
                    )
                }
            }
            Text(
                text = stringResource(Res.string.pdfviewer_no_document_prompt),
                style = LumoTheme.typography.h2,
                color = LumoTheme.colors.textSecondary,
            )
        }
    }
}

/**
 * The bottom navigation bar displaying file name, zoom controls, page indicator,
 * and previous / next buttons.
 *
 * The controls are measured first and always keep their full width; the file name
 * takes the space they leave and is cut short with an ellipsis when it does not fit.
 * A document without pages shows `0 / 0` between its disabled page buttons.
 *
 * @param currentPage Zero-based current page index.
 * @param pageCount Total number of pages.
 * @param fileName Name of the loaded document.
 * @param zoomLevel Current zoom multiplier (1.0 = 100 %).
 * @param onPreviousPage Callback for the "previous" button.
 * @param onNextPage Callback for the "next" button.
 * @param onZoomIn Callback for the "zoom in" button.
 * @param onZoomOut Callback for the "zoom out" button.
 * @param onResetZoom Callback for clicking the zoom percentage label.
 */
@Composable
private fun PdfNavigationBar(
    currentPage: Int,
    pageCount: Int,
    fileName: String,
    zoomLevel: Float,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onResetZoom: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = fileName,
            modifier = Modifier.weight(1f, fill = false).padding(end = 12.dp),
            style = LumoTheme.typography.body2,
            color = LumoTheme.colors.textSecondary,
            overflow = TextOverflow.Ellipsis,
            maxLines = 1,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Button(
                onClick = onZoomOut,
                enabled = zoomLevel > PdfViewerState.MIN_ZOOM,
                variant = ButtonVariant.Ghost,
            ) {
                Text(text = stringResource(Res.string.pdfviewer_zoom_out))
            }

            Button(
                onClick = onResetZoom,
                variant = ButtonVariant.Ghost,
            ) {
                Text(
                    text = stringResource(
                        Res.string.pdfviewer_zoom_percentage,
                        (zoomLevel * 100).roundToInt(),
                    ),
                    style = LumoTheme.typography.body2,
                )
            }

            Button(
                onClick = onZoomIn,
                enabled = zoomLevel < PdfViewerState.MAX_ZOOM,
                variant = ButtonVariant.Ghost,
            ) {
                Text(text = stringResource(Res.string.pdfviewer_zoom_in))
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onPreviousPage,
                enabled = currentPage > 0,
                variant = ButtonVariant.Ghost,
            ) {
                Text(text = stringResource(Res.string.pdfviewer_previous_page))
            }

            Text(
                text = stringResource(
                    Res.string.pdfviewer_page_indicator,
                    minOf(currentPage + 1, pageCount),
                    pageCount,
                ),
                style = LumoTheme.typography.body2,
            )

            Button(
                onClick = onNextPage,
                enabled = currentPage < pageCount - 1,
                variant = ButtonVariant.Ghost,
            ) {
                Text(text = stringResource(Res.string.pdfviewer_next_page))
            }
        }
    }
}
