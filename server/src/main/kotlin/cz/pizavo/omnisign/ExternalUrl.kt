package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ServerConfig
import java.net.InetAddress

/**
 * Derive the externally reachable base URL for the server.
 *
 * Used to build OAuth2 redirect URIs. Reads the `OMNISIGN_EXTERNAL_URL` environment
 * variable first, falling back to constructing a URL from
 * [ListenConfig.host][cz.pizavo.omnisign.config.ListenConfig.host] and the active port/scheme.
 * A host that binds every address, as [bindsEveryAddress] decides, stands for `localhost` there.
 * An IPv6 literal such as `::1` is put in brackets, as a URL writes it, so that its colons are not
 * read as the port's, and the `%` before its zone ID, as in `fe80::1%eth0`, is written `%25`, as
 * RFC 6874 has a URL write it.
 *
 * @param serverConfig Current server configuration.
 * @param env Reads an environment variable; the process environment unless a test supplies another.
 * @return Base URL string (no trailing slash).
 */
internal fun resolveExternalUrl(serverConfig: ServerConfig, env: (String) -> String? = System::getenv): String {
	env("OMNISIGN_EXTERNAL_URL")?.takeIf { it.isNotBlank() }?.let { return it.trimEnd('/') }

	val proxyEnabled = serverConfig.proxy?.enabled == true
	val tlsActive = serverConfig.tls != null && !proxyEnabled
	val scheme = if (tlsActive) "https" else "http"
	val port = if (tlsActive) serverConfig.tls.port else serverConfig.listen.port
	val listenHost = serverConfig.listen.host
	val host = when {
		bindsEveryAddress(listenHost) -> "localhost"
		':' in listenHost -> "[${listenHost.removeSurrounding("[", "]").replace("%", "%25")}]"
		else -> listenHost
	}
	return "$scheme://$host:$port"
}

/**
 * Whether the listen [host] binds every address of the machine rather than one a browser can be
 * sent to: an IP literal that names no address, in any spelling Java reads, such as `0.0.0.0`,
 * `::`, `::0`, `[::]` or `0:0:0:0:0:0:0:0`. A host name is not looked up, and counts as no such
 * literal.
 */
private fun bindsEveryAddress(host: String): Boolean =
	try {
		InetAddress.ofLiteral(host).isAnyLocalAddress
	} catch (_: IllegalArgumentException) {
		false
	}
