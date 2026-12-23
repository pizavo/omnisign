package cz.pizavo.omnisign.web

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Text

/**
 * The page the web app shows in place of [cz.pizavo.omnisign.App] while it cannot render the app itself: a narrow
 * column in the middle of the window, under the deployment's name and, where the page has one, a heading.
 *
 * It belongs to no theme of its own, so the caller provides one.
 *
 * @param organizationName Deploy-time branding label shown at the top, or the plain product name when `null`.
 * @param heading What the page is about, or `null` for a page that only asks the user to wait.
 * @param content What the page says and offers, below the heading.
 */
@Composable
fun GatePage(organizationName: String?, heading: String?, content: @Composable ColumnScope.() -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().background(LumoTheme.colors.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = COLUMN_MAX_WIDTH_DP.dp).padding(COLUMN_PADDING_DP.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(ITEM_SPACING_DP.dp),
        ) {
            Text(
                text = organizationName ?: DEFAULT_BRAND,
                color = LumoTheme.colors.textSecondary,
                style = LumoTheme.typography.label1,
            )
            if (heading != null) {
                Text(
                    text = heading,
                    color = LumoTheme.colors.text,
                    style = LumoTheme.typography.h2,
                )
            }
            content()
        }
    }
}

/** Product name shown when the deployment set no branding of its own. */
private const val DEFAULT_BRAND = "OmniSign"

private const val COLUMN_MAX_WIDTH_DP = 360
private const val COLUMN_PADDING_DP = 24
private const val ITEM_SPACING_DP = 16
