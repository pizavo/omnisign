package cz.pizavo.omnisign.ui.platform

import kotlinx.coroutines.flow.StateFlow

/**
 * Pending password request exposed to the Compose UI layer.
 *
 * Each request is its own: two with the same prompt and title are not equal, so that each is shown in a
 * dialog of its own and its answer reaches it alone.
 *
 * @property prompt Message shown to the user describing what the password is for.
 * @property title Dialog title text.
 */
class PasswordDialogRequest(
	val prompt: String,
	val title: String,
)

/**
 * Platform-agnostic controller for the password dialog.
 *
 * The Compose UI observes [request] and renders a [cz.pizavo.omnisign.ui.layout.PasswordDialog]
 * when non-null. On confirmation or cancellation the UI calls [complete] with the request it shows
 * to dismiss the dialog and unblock the background thread that initiated the request.
 *
 * The JVM implementation (`ComposePasswordCallback`)
 * bridges this to the blocking [cz.pizavo.omnisign.platform.PasswordCallback] interface
 * expected by the DSS layer.
 */
interface PasswordDialogController {

	/**
	 * Observable password request.
	 *
	 * Non-null when a background operation needs the user to enter a password.
	 * The Compose layer should render the password dialog and call [complete]
	 * with the result.
	 */
	val request: StateFlow<PasswordDialogRequest?>

	/**
	 * Complete [request], if it is the request pending; an answer to a request already answered, as
	 * from a second click on its dialog, is dropped.
	 *
	 * @param request The request the answer was given for.
	 * @param password The password entered by the user, or `null` to signal cancellation.
	 */
	fun complete(request: PasswordDialogRequest, password: String?)
}

