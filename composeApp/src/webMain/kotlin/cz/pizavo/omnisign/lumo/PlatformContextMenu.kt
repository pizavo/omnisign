package cz.pizavo.omnisign.lumo

import androidx.compose.runtime.Composable

/**
 * Web: passthrough, so [content] is emitted unchanged. The browser's native context menu never
 * opens over the app, because the canvas Compose draws on cancels its `contextmenu` event.
 * A right click on a text field or on selectable text opens Compose's own context menu instead,
 * drawn in fixed default colours, black on white, whatever the Lumo theme. Compose's web
 * foundation offers no `LocalContextMenuRepresentation`, so that menu cannot currently be
 * themed from here.
 */
@Composable
actual fun ProvidePlatformContextMenu(content: @Composable () -> Unit) {
    content()
}
