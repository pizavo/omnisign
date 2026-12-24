package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.domain.model.text.LocalizableText

/**
 * Pending password request exposed to the Compose UI layer.
 *
 * Each request is its own: two with the same prompt and title are not equal, so that each is shown in a
 * dialog of its own and its answer reaches it alone. Its texts are kept without a language, so that the
 * dialog shows them in the one the app is set to at that moment.
 *
 * @property prompt Message shown to the user describing what the password is for.
 * @property title Dialog title text.
 */
class PasswordDialogRequest(
	val prompt: LocalizableText,
	val title: LocalizableText,
)
