package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * The fields in which a form edits a timestamp server, which the settings dialog and the profile editor have in
 * common, so that both put them onto a configuration that was changed meanwhile by the same rule ([putOnto]).
 *
 * @property enabled Whether the timestamp server section is on.
 * @property url The URL of the timestamp server.
 * @property username The username the server asks for, blank for none.
 * @property password A password entered since the form was loaded, empty for none.
 * @property loaded The timestamp server the configuration named when the form was loaded, whose credential key a
 *   save without a new [password] keeps while the form stays on its server.
 * @property timeout The timeout of a request in milliseconds, as the text field holds it.
 * @property hashAlgorithm The hash algorithm of a request.
 */
internal data class TimestampServerFields(
	val enabled: Boolean,
	val url: String,
	val username: String,
	val password: Sensitive<String>,
	val loaded: TimestampServerConfig?,
	val timeout: String,
	val hashAlgorithm: HashAlgorithm,
) {

	/**
	 * These fields as they are to be saved over [stored], the fields of the timestamp server the configuration
	 * holds by then, when the form was loaded as [loadedForm].
	 *
	 * Whether there is a server, its URL, the username and the password are one setting. Once the user changed any
	 * of them, the server of the form is the one to save, with the credential key of the server it was [loaded]
	 * with. Otherwise the stored server stays, with a credential key of its own. So a password is never paired with
	 * another server than the one it was stored for.
	 *
	 * The timeout and the hash algorithm are settings of their own, each saved as stored unless the user changed it,
	 * as long as the stored ones are those of a server the form knows: the one it was loaded with or the one it
	 * names now. When the form's server takes the place of any other one, or of none, it comes with the timeout and
	 * the hash algorithm the form shows.
	 */
	fun putOnto(stored: TimestampServerFields, loadedForm: TimestampServerFields): TimestampServerFields {
		val server = if (namesServerOf(loadedForm)) stored else this
		return if (server === stored || stored.isAt(loadedForm.url) || stored.isAt(url)) {
			server.copy(
				timeout = valueToSave(timeout, loadedForm.timeout, stored.timeout),
				hashAlgorithm = valueToSave(hashAlgorithm, loadedForm.hashAlgorithm, stored.hashAlgorithm),
			)
		} else {
			server
		}
	}

	/** Whether these fields hold a timestamp server whose URL is [serverUrl]. */
	private fun isAt(serverUrl: String): Boolean = enabled && url.trim() == serverUrl.trim()

	/** Whether these fields and the [other] ones agree on the server and the login to it. */
	private fun namesServerOf(other: TimestampServerFields): Boolean =
		enabled == other.enabled && url == other.url && username == other.username && password == other.password
}
