package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.platform.UriHandler
import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.externallink_toast_open_failed

/**
 * A [UriHandler] that opens each link through [delegate], the platform's own handler, and names a link
 * [delegate] fails to open in a toast on [toastService], instead of letting the failure leave the click.
 *
 * The desktop's handler throws when no browser can be started for a link, such as where no application
 * handles `https` links. An exception that leaves a click reaches Compose's window exception handler, which
 * shows an error dialog and closes the window, and closing the main window quits the app.
 *
 * @property delegate The handler that opens the link: Compose's on the desktop, the web entry point's on the web.
 * @property toastService The service that shows the toast naming a link [delegate] failed to open.
 */
class FailureReportingUriHandler(
	private val delegate: UriHandler,
	private val toastService: ToastService,
) : UriHandler {

	/** Opens [uri] through [delegate], or, when [delegate] throws, shows a toast that names [uri]. */
	override fun openUri(uri: String) {
		try {
			delegate.openUri(uri)
		} catch (_: Exception) {
			toastService.show(
				ToastMessage(
					text = ToastText.Resource(Res.string.externallink_toast_open_failed, listOf(uri)),
					duration = ToastDuration.Long,
				)
			)
		}
	}
}
