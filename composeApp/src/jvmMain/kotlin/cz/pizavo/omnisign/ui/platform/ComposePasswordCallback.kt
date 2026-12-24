package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Compose Desktop implementation of [PasswordCallback] and [PasswordDialogController].
 *
 * When the DSS layer needs a password (e.g., for a PKCS#12 keystore or a hardware token PIN),
 * it calls [requestPassword] from a background thread. This implementation posts a
 * [PasswordDialogRequest] that the Compose UI observes via the [request] flow.
 * The background thread blocks (via [runBlocking]) until [complete] is called from the UI.
 *
 * Prompts are shown one at a time, in the order they are asked for: a request made while another
 * is shown waits until that one is answered, and each caller gets the answer given to its own
 * prompt, so that a PIN typed for one token never reaches another.
 */
class ComposePasswordCallback : PasswordCallback, PasswordDialogController {

	private val _request = MutableStateFlow<PasswordDialogRequest?>(null)

	override val request: StateFlow<PasswordDialogRequest?> = _request.asStateFlow()

	/**
	 * Lets one prompt be shown at a time, the others waiting in the order they were asked for.
	 */
	private val prompts = Mutex()

	/**
	 * The prompt shown and the answer its caller waits for, or `null` while no prompt is shown.
	 */
	@Volatile
	private var pending: Pair<PasswordDialogRequest, CompletableDeferred<Sensitive<String>?>>? = null

	/**
	 * Request a password from the user via a Compose dialog.
	 *
	 * This method blocks the calling thread until the dialog is dismissed, and while another prompt
	 * is shown, until that one has been answered first.
	 *
	 * @param prompt Message describing what the password is for, which the dialog shows in the app's language.
	 * @param title Dialog title text, shown in the app's language too.
	 * @return The entered password, or `null` if the user canceled.
	 */
	override fun requestPassword(prompt: LocalizableText, title: LocalizableText): Sensitive<String>? = runBlocking {
		prompts.withLock {
			val shown = PasswordDialogRequest(prompt = prompt, title = title)
			val answer = CompletableDeferred<Sensitive<String>?>()
			pending = shown to answer
			_request.value = shown
			try {
				answer.await()
			} finally {
				pending = null
				_request.value = null
			}
		}
	}

	/**
	 * Complete [request] with the given value, if it is the prompt shown; an answer to a prompt
	 * already answered, as from a second click on its dialog, is dropped.
	 *
	 * @param request The prompt the answer was given for.
	 * @param password The password entered by the user, or `null` to signal cancellation.
	 */
	override fun complete(request: PasswordDialogRequest, password: Sensitive<String>?) {
		val (shown, answer) = pending ?: return
		if (shown === request) answer.complete(password)
	}
}
