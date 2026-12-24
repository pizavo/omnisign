package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.platform.UriHandler
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.browser.window

private val logger = KotlinLogging.logger {}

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
     * The browser can still refuse an address [isWebUrl] accepts, such as one whose host has a label that only looks
     * like an internationalized one. Its exception reaches Kotlin as a `JsException`, which is no [Exception], so
     * neither a click nor [FailureReportingUriHandler] would catch it. It is logged, and thrown on as the exception
     * [UriHandler] promises, which that handler turns into a toast that names the link.
     *
     * @param uri The URL to open.
     * @throws IllegalArgumentException when the browser refuses to open [uri].
     */
    override fun openUri(uri: String) {
        if (!isWebUrl(uri)) return
        try {
            window.open(uri, "_blank", "noopener,noreferrer")
        } catch (failure: Throwable) {
            logger.warn(failure) { "The browser refused to open $uri" }
            throw IllegalArgumentException("The browser refused to open $uri", failure)
        }
    }
}
