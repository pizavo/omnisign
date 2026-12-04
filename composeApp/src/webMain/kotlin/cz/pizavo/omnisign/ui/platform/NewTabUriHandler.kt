package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.platform.UriHandler
import kotlinx.browser.window

/**
 * Opens links in a new browser tab that has no hold on the app's tab.
 *
 * Compose's own handler on the web calls `window.open(uri, "_blank")` with whatever it is given. The page it opens
 * gets `window.opener`, through which it can send the app's tab to an address of its choosing, and a `javascript:`
 * URL runs its script with the app's origin. This handler opens only the web addresses [isWebUrl] accepts, and asks
 * for `noopener` and `noreferrer`, so the new tab gets neither `window.opener` nor a `Referer` that names the app's
 * address. It ignores any other URL.
 */
class NewTabUriHandler : UriHandler {

    /**
     * Opens [uri] in a new tab without `window.opener` or a referrer, or does nothing when [isWebUrl] refuses it.
     *
     * @param uri The URL to open.
     */
    override fun openUri(uri: String) {
        if (isWebUrl(uri)) window.open(uri, "_blank", "noopener,noreferrer")
    }
}
