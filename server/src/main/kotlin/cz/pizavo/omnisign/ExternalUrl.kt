package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ServerConfig

/**
 * The listen hosts that bind every address of the machine, IPv4's and IPv6's, rather than one a
 * browser can be sent to.
 */
private val WILDCARD_HOSTS = setOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0")

/**
 * Derive the externally reachable base URL for the server.
 *
 * Used to build OAuth2 redirect URIs. Reads the `OMNISIGN_EXTERNAL_URL` environment
 * variable first, falling back to constructing a URL from
 * [ListenConfig.host][cz.pizavo.omnisign.config.ListenConfig.host] and the active port/scheme.
 * A host that binds every address, `0.0.0.0` or IPv6's `::`, stands for `localhost` there, and an
 * IPv6 literal such as `::1` is put in brackets, as a URL writes it, so that its colons are not read
 * as the port's.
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
		listenHost in WILDCARD_HOSTS -> "localhost"
		':' in listenHost && !listenHost.startsWith("[") -> "[$listenHost]"
		else -> listenHost
	}
	return "$scheme://$host:$port"
}
