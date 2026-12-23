package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.data.repository.ProxyLogin
import java.net.URI

/**
 * The proxies the environment variables name ([readEnvironmentProxySettings]) and the hosts reached
 * without them.
 *
 * @property http The proxy of `http://` URLs, from `http_proxy` or `HTTP_PROXY`, or `null` for none.
 * @property https The proxy of `https://` URLs, from `https_proxy` or `HTTPS_PROXY`, or `null` for none.
 * @property bypass The entries of `no_proxy` or `NO_PROXY` that write a rule, each as written, with
 *   that rule.
 * @property bypassVariable The variable [bypass] comes from, or `null` when neither is set.
 */
data class EnvironmentProxySettings(
	val http: EnvironmentProxy? = null,
	val https: EnvironmentProxy? = null,
	val bypass: List<Pair<String, NoProxyRule>> = emptyList(),
	val bypassVariable: String? = null,
) {

	/**
	 * The proxy a request to [uri] goes through: the one of its scheme, `http` or `https`, unless a
	 * [bypass] rule matches its host and port, or `null` when it goes directly, as a request of any
	 * other scheme does.
	 */
	fun proxyFor(uri: URI): EnvironmentProxy? {
		val (proxy, defaultPort) = when (uri.scheme?.lowercase()) {
			"http" -> http to HTTP_PORT
			"https" -> https to HTTPS_PORT
			else -> return null
		}
		val authority = UrlAuthority.of(uri) ?: return proxy
		val host = authority.host.lowercase().removeSuffix(".")
		val address = NoProxyRule.ipLiteral(host)
		val port = authority.port ?: defaultPort
		return proxy.takeUnless { bypass.any { (_, rule) -> rule.matches(host, address, port) } }
	}

	/** The logins of [http] and [https], once each. */
	fun logins(): List<ProxyLogin> = listOfNotNull(http?.login(), https?.login()).distinct()

	companion object {
		/** The port of an `http://` URL that names none. */
		private const val HTTP_PORT = 80

		/** The port of an `https://` URL that names none. */
		private const val HTTPS_PORT = 443
	}
}
