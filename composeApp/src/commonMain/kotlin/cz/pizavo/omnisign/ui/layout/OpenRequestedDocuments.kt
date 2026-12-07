package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import cz.pizavo.omnisign.ui.platform.DocumentOpenController
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.ensureActive

/**
 * Opens each document the operating system asks the app to open, through [open], and then takes the request from
 * [controller], but only while [held] is `false`.
 *
 * A signing or timestamp dialog works on the document that was open when it opened, and the document it produces
 * is loaded into the viewer once it closes. A request opened meanwhile would put another document in the viewer
 * under the dialog, only for that load to replace it, so a request waits while [held] is `true`: an open already
 * under way is cut short, and once [held] turns `false`, the newest request opens.
 *
 * A newer request cancels the open of an older one still loading. An open that is cut short, by a newer request,
 * by [held] or because this leaves the composition, takes no request, even when [open] lets the cancellation pass
 * unnoticed, and a request is taken only while it is still the one waiting, so a newer request is never lost to an
 * older one's open.
 *
 * @param controller The source of the operating system's requests, or `null` where the platform makes none.
 * @param held Whether a request has to wait.
 * @param open Loads a requested document into the viewer and the panels.
 */
@Composable
fun OpenRequestedDocuments(
	controller: DocumentOpenController?,
	held: Boolean,
	open: suspend (PlatformFile) -> Unit,
) {
	val requests = controller ?: return
	val request by requests.request.collectAsState()
	val currentOpen by rememberUpdatedState(open)
	LaunchedEffect(request, held) {
		val file = request ?: return@LaunchedEffect
		if (held) return@LaunchedEffect
		currentOpen(file)
		ensureActive()
		requests.consume(file)
	}
}

/**
 * Whether the documents the operating system asks to open wait, the `held` the shell passes to
 * [OpenRequestedDocuments]: while the Sign or the Timestamp dialog works on the document open at the time, and
 * while a document one of them produced loads into the viewer after it closes, a load that would otherwise replace a
 * document opened meanwhile.
 *
 * @param signingDialogOpen Whether the Sign dialog is open.
 * @param timestampDialogOpen Whether the Timestamp dialog is open.
 * @param producedDocumentLoading Whether a document a dialog produced is loading into the viewer.
 * @return Whether the requests wait.
 */
fun openRequestsHeld(
	signingDialogOpen: Boolean,
	timestampDialogOpen: Boolean,
	producedDocumentLoading: Boolean,
): Boolean = signingDialogOpen || timestampDialogOpen || producedDocumentLoading
