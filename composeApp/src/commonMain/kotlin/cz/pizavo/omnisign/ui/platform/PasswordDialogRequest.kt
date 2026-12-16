package cz.pizavo.omnisign.ui.platform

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
