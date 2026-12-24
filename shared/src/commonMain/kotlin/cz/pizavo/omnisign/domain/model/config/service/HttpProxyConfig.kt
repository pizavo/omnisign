package cz.pizavo.omnisign.domain.model.config.service

import cz.pizavo.omnisign.domain.model.value.Sensitive
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * The HTTP proxy OmniSign sends its online requests through: those to the timestamp server, the
 * OCSP responders and CRLs, the trusted lists and the issuers of certificates. Set, it takes the
 * place of the proxy the operating system's settings or the JVM's proxy properties name.
 *
 * One proxy serves `http` and `https` URLs alike: a request to an `https` URL goes through it as a
 * tunnel (`CONNECT`), so the proxy sees the host and port but not the request.
 *
 * The password is never stored here, as with [TimestampServerConfig]: [credentialKey] names its
 * entry in the OS keychain, and [runtimePassword] carries one the server reads from its secrets for
 * the running process alone.
 *
 * @property host The proxy's host name or IP address.
 * @property port The proxy's port.
 * @property username The username the proxy asks for, or `null` when it asks for none. A proxy that
 *   takes a Windows login (`NTLM`) gets a domain user written `DOMAIN\user` or `user@domain`.
 * @property credentialKey The account, under [CREDENTIAL_SERVICE], of the keychain entry that holds
 *   the password, as [credentialKeyFor] makes it, or `null` when none is stored. Any other key is
 *   ignored (see [ownCredentialKey]).
 * @property bypassHosts The hosts reached directly rather than through the proxy, matched against a
 *   request's host name in any case: a name or an address, which matches itself, `*.` and a domain,
 *   which matches every name that ends in the domain, or `*`, which matches every host. An IPv6
 *   address stands without brackets and matches only a URL that spells it the same way.
 * @property runtimePassword In-memory password for the current process only. Never serialized, and
 *   used before [credentialKey] when set.
 */
@Serializable
data class HttpProxyConfig(
	val host: String,
	val port: Int,
	val username: String? = null,
	val credentialKey: String? = null,
	val bypassHosts: List<String> = emptyList(),
	@Transient val runtimePassword: Sensitive<String>? = null,
) {
	/**
	 * The [credentialKey] when it is the one that belongs to this [host], [port] and [username], as
	 * [credentialKeyFor] makes it, with the host in any case ([sameHost]); otherwise `null`. A stored
	 * password is looked up by this key only: a configuration that was imported or edited by hand can
	 * name another host together with the key of the real proxy's password, and that password must not
	 * go there. A key that holds a [KEY_TERMINATOR] belongs to no proxy, as the keychain may look it up
	 * by the part before.
	 */
	fun ownCredentialKey(): String? = credentialKey?.takeIf { key ->
		val start = "$username@"
		val end = ":$port"
		username != null && KEY_TERMINATOR !in key && key.startsWith(start) && key.endsWith(end) &&
				sameHost(key.removePrefix(start).removeSuffix(end), host)
	}

	/**
	 * The [credentialKey] a configuration saved with [newHost], [newPort] and [newUsername] and no
	 * new password keeps: this proxy's own ([ownCredentialKey]) while the proxy stays at the same host
	 * and port and the username stays the same, otherwise `null`, so that a password stored for one
	 * proxy is never sent to another, nor one user's sent with another's name.
	 */
	fun credentialKeyKeptFor(newHost: String, newPort: Int, newUsername: String?): String? =
		ownCredentialKey()
			?.takeIf { sameHost(newHost, host) && newPort == port && newUsername == username }

	/** The proxy's address as people write it, `host:port`, with an IPv6 address in brackets. */
	fun hostAndPort(): String = if (':' in host) "[$host]:$port" else "$host:$port"

	companion object {
		/** The keychain service under which the proxy's password is stored. */
		const val CREDENTIAL_SERVICE = "omnisign-proxy"

		/** The lowest port a proxy may be given. */
		const val MIN_PORT = 1

		/** The highest port a proxy may be given. */
		const val MAX_PORT = 65_535

		/**
		 * The [credentialKey], and keychain account, of the password [username] uses at the proxy at
		 * [host] and [port]: `username@host:port`.
		 */
		fun credentialKeyFor(host: String, port: Int, username: String): String = "$username@$host:$port"

		/**
		 * Whether [host] can name a proxy: a host name, an IPv4 address or an IPv6 address without
		 * brackets. A URL, a host followed by its port, or a name with a space or `@` cannot.
		 */
		fun isValidHost(host: String): Boolean = HOST_PATTERN.matches(host)

		/** Whether [port] can be a proxy's port, from [MIN_PORT] to [MAX_PORT]. */
		fun isValidPort(port: Int): Boolean = port in MIN_PORT..MAX_PORT

		/**
		 * Whether [entry] can be in [bypassHosts]: `*`, or a host name or address that
		 * [isValidHost] accepts, alone or after `*.`.
		 */
		fun isValidBypassEntry(entry: String): Boolean =
			entry == WILDCARD || isValidHost(entry.removePrefix(WILDCARD_PREFIX))

		/**
		 * The character that ends a text for the credential store of Windows, which takes the name of an
		 * entry as a C string: a username may hold the key of another proxy's password and a NUL, and the
		 * key made of it would be looked up there by the part before the NUL, the other proxy's.
		 */
		private const val KEY_TERMINATOR = '\u0000'

		/**
		 * Whether [first] and [second] name the same proxy host: they are equal in any case, and both are
		 * valid ([isValidHost]), so that only the letters of ASCII have a case. Others equal one of these
		 * ignoring case too, such as the dotless `ı` an `i`, but the name they stand in is another host's.
		 */
		private fun sameHost(first: String, second: String): Boolean =
			isValidHost(first) && isValidHost(second) && first.equals(second, ignoreCase = true)

		/** The entry of [bypassHosts] that matches every host. */
		private const val WILDCARD = "*"

		/** The start of an entry of [bypassHosts] that matches every name in a domain. */
		private const val WILDCARD_PREFIX = "*."

		/**
		 * A host name or IPv4 address, of letters, digits, dots, hyphens and underscores, or an IPv6
		 * address without brackets, of hexadecimal digits, dots and at least two colons.
		 */
		private val HOST_PATTERN = Regex("""[A-Za-z0-9._-]+|[0-9A-Fa-f.]*:[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*""")
	}
}
