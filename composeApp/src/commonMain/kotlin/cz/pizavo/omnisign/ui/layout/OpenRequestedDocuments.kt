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
 * [controller].
 *
 * A newer request cancels the open of an older one still loading. An open that is cancelled, by a newer request or
 * because this leaves the composition, takes no request, even when [open] lets the cancellation pass unnoticed, and
 * a request is taken only while it is still the one waiting, so a newer request is never lost to an older one's open.
 *
 * @param controller The source of the operating system's requests, or `null` where the platform makes none.
 * @param open Loads a requested document into the viewer and the panels.
 */
@Composable
fun OpenRequestedDocuments(
	controller: DocumentOpenController?,
	open: suspend (PlatformFile) -> Unit,
) {
	val requests = controller ?: return
	val request by requests.request.collectAsState()
	val currentOpen by rememberUpdatedState(open)
	LaunchedEffect(request) {
		val file = request ?: return@LaunchedEffect
		currentOpen(file)
		ensureActive()
		requests.consume(file)
	}
}
