package cz.pizavo.omnisign.lumo

import androidx.compose.runtime.Composable

/**
 * Provides a platform-appropriate, app-styled text selection / context menu around [content].
 *
 * On desktop this installs a Lumo-styled context-menu representation (see the desktop actual)
 * so the right-click selection menu matches the app's own popups. On web the actual is a
 * passthrough, and the menu is not the browser's: the canvas Compose draws on cancels the
 * browser's `contextmenu` event, so its native menu never opens, and a right click on a text
 * field or on selectable text opens Compose's own menu, drawn in fixed default colours (black
 * on white) whatever the Lumo theme, the dark one included. Compose's web foundation has no
 * `LocalContextMenuRepresentation`, so that menu cannot currently be themed.
 *
 * Must be called inside [LumoTheme]'s providers so the desktop representation can read the
 * active [LumoTheme.colors] and [LumoTheme.typography].
 */
@Composable
expect fun ProvidePlatformContextMenu(content: @Composable () -> Unit)
