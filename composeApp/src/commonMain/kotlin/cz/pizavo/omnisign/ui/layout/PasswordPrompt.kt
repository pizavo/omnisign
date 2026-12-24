package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import cz.pizavo.omnisign.ui.model.localized
import cz.pizavo.omnisign.ui.platform.PasswordDialogController
import cz.pizavo.omnisign.ui.platform.PasswordDialogRequest

/**
 * The [PasswordDialog] of [request], in the language the app is set to, answered through [controller].
 *
 * Each request gets a dialog of its own, its field empty, even when it follows another before that one's dialog
 * has left the screen, so that a PIN typed for one prompt can never be confirmed for the next.
 *
 * @param request The prompt to show.
 * @param controller The controller that receives the answer, or `null` where none is bound.
 */
@Composable
fun PasswordPrompt(request: PasswordDialogRequest, controller: PasswordDialogController?) {
	key(request) {
		PasswordDialog(
			title = request.title.localized(),
			prompt = request.prompt.localized(),
			onConfirm = { controller?.complete(request, it) },
			onCancel = { controller?.complete(request, null) },
		)
	}
}
