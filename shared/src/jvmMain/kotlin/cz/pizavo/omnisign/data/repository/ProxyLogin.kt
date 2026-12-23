package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import org.apache.hc.client5.http.auth.Credentials
import org.apache.hc.client5.http.auth.NTCredentials
import org.apache.hc.client5.http.auth.StandardAuthScheme
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials
import java.net.IDN

/**
 * The login OmniSign gives a proxy that asks for one: the proxy's [host] and [port], and the
 * [username] and [password] it is sent, in the form each authentication scheme takes.
 *
 * A [username] written `DOMAIN\user` reaches an NTLM proxy as the user `user` of the domain
 * `DOMAIN`, and one written `user@domain`, or with no domain at all, as written and with no
 * domain, as Windows sends a user principal name. `Basic` and `Digest` get the [username] as
 * written.
 *
 * @property host The proxy's host, as the proxy setting names it.
 * @property port The proxy's port.
 * @property username The username the proxy is sent.
 * @property password The password the proxy is sent, empty when only a username was given.
 */
data class ProxyLogin(
	val host: String,
	val port: Int,
	val username: String,
	val password: Sensitive<String>,
) {

	/**
	 * The schemes this login is sent in, in the order they are preferred: `NTLM`, `Digest` and `Basic`.
	 * One without a password is sent in `Basic` alone, as curl does: an `NTLM` or `Digest` response made
	 * from an empty password is a failed logon, and a Windows domain locks an account after a few.
	 */
	fun schemes(): List<String> =
		if (password.value.isEmpty()) listOf(StandardAuthScheme.BASIC) else PASSWORD_SCHEMES

	/** Whether this login is sent in the scheme named [scheme], in any case ([schemes]). */
	fun isSentIn(scheme: String?): Boolean = schemes().any { it.equals(scheme, ignoreCase = true) }

	/** The proxy's address as people write it ([HttpProxyConfig.hostAndPort]). */
	fun hostAndPort(): String = HttpProxyConfig(host, port).hostAndPort()

	/**
	 * Whether this is the login of the proxy at [proxyHost], in any case, and [proxyPort]. An internationalized
	 * name matches in its `xn--` spelling too, which HttpClient turns into Unicode.
	 */
	fun matches(proxyHost: String?, proxyPort: Int): Boolean =
		proxyHost != null && port == proxyPort &&
				IDN.toUnicode(host).equals(IDN.toUnicode(proxyHost), ignoreCase = true)

	/**
	 * The credentials the scheme named [scheme] takes: NT credentials for `NTLM`, with the domain
	 * a `DOMAIN\user` username names, and the username and password as written for any other.
	 */
	@Suppress("DEPRECATION")
	fun credentialsFor(scheme: String?): Credentials =
		if (scheme.equals(StandardAuthScheme.NTLM, ignoreCase = true)) {
			val domain = username.substringBefore(DOMAIN_SEPARATOR, "").ifEmpty { null }
			NTCredentials(username.substringAfter(DOMAIN_SEPARATOR), password.value.toCharArray(), null, domain)
		} else {
			UsernamePasswordCredentials(username, password.value.toCharArray())
		}

	companion object {
		/** What separates the domain from the user in a `DOMAIN\user` username. */
		private const val DOMAIN_SEPARATOR = '\\'

		/** The schemes a username and its password are sent in, `Basic`, which shows the password, last. */
		private val PASSWORD_SCHEMES =
			listOf(StandardAuthScheme.NTLM, StandardAuthScheme.DIGEST, StandardAuthScheme.BASIC)
	}
}
