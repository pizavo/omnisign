package cz.pizavo.omnisign.ui.platform

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import cz.pizavo.omnisign.lumo.LumoTheme

/**
 * Scrollable column with a [VerticalScrollbar] overlaid on its right edge, so the user can see where they are in
 * content that overflows and drag the thumb to move through it. The web app needs it as much as the desktop does:
 * Compose draws the page into a canvas, so the browser shows no scrollbar of its own.
 *
 * In light mode the thumb is derived from the theme's `textSecondary` colour (`Gray700`) for good contrast on the
 * white surface. In dark mode the thumb uses the theme's `background` colour (`Gray900 ≈ #282828`) so it sits subtly
 * against the very dark surface (`#1E1E1E`).
 *
 * The [modifier] is applied to the outer container. [contentPadding] is applied inside the scroll viewport so
 * padding is not clipped when content overflows.
 *
 * @param modifier Applied to the outer layout container (e.g. `Modifier.fillMaxSize()`).
 * @param verticalArrangement Vertical spacing strategy for the column children.
 * @param horizontalAlignment Horizontal alignment for the column children.
 * @param contentPadding Inner padding applied inside the scroll viewport.
 * @param content Column content slot.
 */
@Composable
fun VerticalScrollableColumn(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    contentPadding: PaddingValues = PaddingValues(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    val colors = LumoTheme.colors
    val isDark = colors.surface.luminance() < 0.5f
    val (unhoverColor, hoverColor) = if (isDark) {
        colors.background.copy(alpha = 0.8f) to colors.background
    } else {
        colors.textSecondary.copy(alpha = 0.4f) to colors.textSecondary.copy(alpha = 0.9f)
    }
    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(contentPadding),
            verticalArrangement = verticalArrangement,
            horizontalAlignment = horizontalAlignment,
            content = content,
        )
        CompositionLocalProvider(
            LocalScrollbarStyle provides LocalScrollbarStyle.current.copy(
                unhoverColor = unhoverColor,
                hoverColor = hoverColor,
            )
        ) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scrollState),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
            )
        }
    }
}
