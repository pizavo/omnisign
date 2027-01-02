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
	 * with. Otherwise the stored server stays, with a credential key of its own, and takes only a timeout or a hash
	 * algorithm that the user changed. So a password is never paired with another server than the one it was stored
	 * for.
	 */
	fun putOnto(stored: TimestampServerFields, loadedForm: TimestampServerFields): TimestampServerFields =
		if (namesServerOf(loadedForm)) {
			stored.copy(
				timeout = valueToSave(timeout, loadedForm.timeout, stored.timeout),
				hashAlgorithm = valueToSave(hashAlgorithm, loadedForm.hashAlgorithm, stored.hashAlgorithm),
			)
		} else {
			this
		}

	/** Whether these fields and the [other] ones agree on the server and the login to it. */
	private fun namesServerOf(other: TimestampServerFields): Boolean =
		enabled == other.enabled && url == other.url && username == other.username && password == other.password
}
