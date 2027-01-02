package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * The proxy fields of the settings dialog, which edit [cz.pizavo.omnisign.domain.model.config.GlobalConfig.proxy],
 * the HTTP proxy every online request goes through while it is set.
 *
 * The password is held for the current edit session only: a save stores it in the OS credential
 * store under [newPasswordKey], which names the username, host and port, and the configuration
 * names that key, never the password.
 *
 * @property enabled Whether the proxy section is on; a save with it off removes the proxy, so that
 *   online requests follow the operating system's proxy settings.
 * @property host The proxy's host name or IP address, without a scheme or a port.
 * @property port The proxy's port, as the text field holds it.
 * @property username The username the proxy asks for, blank for none.
 * @property password A password entered in this edit session, empty for none.
 * @property hasStoredPassword Whether the credential store holds a password under the key of [loaded], and
 *   that key belongs to its host, port and username.
 * @property loaded The proxy as the configuration named it when the dialog loaded it, or as the last
 *   save wrote it; a save without a new [password] keeps its credential key while the form stays on
 *   its host and port with its username (see [saved]).
 * @property bypassHosts The hosts reached directly, separated by commas, as the text field holds them.
 */
data class ProxyEditState(
	val enabled: Boolean = false,
	val host: String = "",
	val port: String = "",
	val username: String = "",
	val password: Sensitive<String> = Sensitive(""),
	val hasStoredPassword: Boolean = false,
	val loaded: HttpProxyConfig? = null,
	val bypassHosts: String = "",
) {

	/** The port [port] names, or `null` when it is not a whole number. */
	private val portNumber: Int?
		get() = port.trim().toIntOrNull()

	/** The username a save writes, or `null` for a blank one. */
	private val effectiveUsername: String?
		get() = username.trim().ifEmpty { null }

	/** The entries of [bypassHosts], split at commas and white space. */
	val bypassEntries: List<String>
		get() = bypassHosts.split(',', ' ', '\t', '\n').map { it.trim() }.filter { it.isNotEmpty() }

	/**
	 * The error a save reports for the first proxy field it cannot save, or `null` when there is none
	 * or the section is off: a host that is not a host name or an IP address, a port outside
	 * [HttpProxyConfig.MIN_PORT]–[HttpProxyConfig.MAX_PORT], a bypass entry that is not a host name,
	 * `*.` and a domain, or `*`, and a password entered without the username the credential store
	 * keeps it under.
	 */
	val fieldError: SettingsError?
		get() {
			if (!enabled) return null
			val badEntry = bypassEntries.firstOrNull { !HttpProxyConfig.isValidBypassEntry(it) }
			return when {
				!HttpProxyConfig.isValidHost(host.trim()) -> SettingsError.ProxyHostInvalid
				portNumber?.let(HttpProxyConfig::isValidPort) != true -> SettingsError.ProxyPortInvalid
				badEntry != null -> SettingsError.ProxyBypassInvalid(badEntry)
				password.value.isNotEmpty() && effectiveUsername == null -> SettingsError.ProxyPasswordNeedsUsername
				else -> null
			}
		}

	/**
	 * Whether a save stores the [password] in the credential store: the section is on, a password was
	 * entered, and the username its key names is set.
	 */
	val storesPassword: Boolean
		get() = enabled && password.value.isNotEmpty() && effectiveUsername != null

	/**
	 * The credential key a save stores a newly entered [password] under, which names the [username],
	 * [host] and [port], as [HttpProxyConfig.credentialKeyFor] builds it.
	 */
	val newPasswordKey: String
		get() = HttpProxyConfig.credentialKeyFor(host.trim(), portNumber ?: 0, username.trim())

	/**
	 * The credential key of [loaded] while the form stays on its host and port with its username, as
	 * [HttpProxyConfig.credentialKeyKeptFor] tells, otherwise `null`.
	 */
	private val keptPasswordKey: String?
		get() = loaded?.credentialKeyKeptFor(host.trim(), portNumber ?: 0, effectiveUsername)

	/**
	 * Whether a save without a new [password] keeps using the password stored earlier: one is stored,
	 * and the form stays on the host, port and username it was stored for.
	 */
	val keepsStoredPassword: Boolean
		get() = enabled && hasStoredPassword && effectiveUsername != null && keptPasswordKey != null

	/**
	 * Whether a save without a new [password] stops using the password stored earlier, because the form
	 * names another host, port or username than the one it was stored for.
	 */
	val leavesStoredPasswordBehind: Boolean
		get() = enabled && hasStoredPassword && effectiveUsername != null && keptPasswordKey == null

	/**
	 * The proxy a save writes, or `null` when the section is off. Its credential key is
	 * [newPasswordKey] when a new [password] is entered, as the save stores the password there, the key
	 * of [loaded] while the form stays on its host, port and username, and `null` otherwise, also
	 * without a username.
	 */
	val saved: HttpProxyConfig?
		get() {
			if (!enabled) return null
			val user = effectiveUsername
			return HttpProxyConfig(
				host = host.trim(),
				port = portNumber ?: 0,
				username = user,
				credentialKey = when {
					user == null -> null
					password.value.isNotEmpty() -> newPasswordKey
					else -> keptPasswordKey
				},
				bypassHosts = bypassEntries,
			)
		}

	/**
	 * These fields as they are to be saved over [stored], the fields of the proxy the configuration holds by then,
	 * when the form was loaded as [loadedForm].
	 *
	 * Whether there is a proxy, its host, port, username and password are one setting. Once the user changed any of
	 * them, the proxy of the form is the one to save, with the credential key of the proxy it was [loaded] with.
	 * Otherwise the stored proxy stays, with a credential key of its own, so that a password is never paired with
	 * another proxy than the one it was stored for. The hosts reached directly are a setting of their own, unless
	 * the stored configuration has no proxy whose hosts they would be.
	 */
	fun putOnto(stored: ProxyEditState, loadedForm: ProxyEditState): ProxyEditState {
		val proxy = if (namesProxyOf(loadedForm)) stored else this
		return if (stored.enabled) {
			proxy.copy(bypassHosts = valueToSave(bypassHosts, loadedForm.bypassHosts, stored.bypassHosts))
		} else {
			proxy
		}
	}

	/** Whether this form and the [other] one agree on the proxy and the login to it. */
	private fun namesProxyOf(other: ProxyEditState): Boolean =
		enabled == other.enabled && host == other.host && port == other.port && username == other.username &&
			password == other.password

	/**
	 * This form once [written], the form as a save wrote it, is saved: [loaded] is the proxy the save
	 * wrote, and [hasStoredPassword] tells whether a password is stored under its key, the one the
	 * save stored when [passwordKept], or the one kept from before. The [password] is cleared when the
	 * save stored it and it was not changed meanwhile.
	 */
	fun savedAs(written: ProxyEditState, passwordKept: Boolean): ProxyEditState {
		val stored = if (written.storesPassword) passwordKept else written.keepsStoredPassword
		val unchanged = username == written.username && password == written.password
		return copy(
			hasStoredPassword = stored,
			loaded = written.saved,
			password = if (passwordKept && unchanged) Sensitive("") else password,
		)
	}

	companion object {

		/**
		 * The form for [proxy], the proxy the configuration names, or a form with its section off
		 * for none; [hasStoredPassword] tells whether a password is stored under its key.
		 */
		fun from(proxy: HttpProxyConfig?, hasStoredPassword: Boolean = false): ProxyEditState = ProxyEditState(
			enabled = proxy != null,
			host = proxy?.host.orEmpty(),
			port = proxy?.port?.toString().orEmpty(),
			username = proxy?.username.orEmpty(),
			hasStoredPassword = hasStoredPassword,
			loaded = proxy,
			bypassHosts = proxy?.bypassHosts.orEmpty().joinToString(", "),
		)
	}
}
