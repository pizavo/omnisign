package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * The HTTP proxy the server sends its online requests through, the `outboundProxy:` block of
 * `server.yml`: the requests to timestamp servers, OCSP responders and CRLs, the trusted lists, the
 * issuers of certificates that a document does not carry, and the identity providers. Every one of
 * them goes through it, `http` and `https` URLs alike, except those to the hosts [bypassHosts] names.
 * Only a request to an identity provider at an `http` URL fails instead, since the proxy could read
 * the secrets in it ([cz.pizavo.omnisign.data.repository.OutboundHttpClient]).
 *
 * Without this block, the server follows the Java system properties that name a proxy
 * (`http.proxyHost`, `https.proxyHost`, `http.nonProxyHosts`). It is not the `proxy:` block, which
 * describes the reverse proxy in front of the server.
 *
 * @property host The proxy's host name or IP address, without a scheme or a port.
 * @property port The proxy's port, from 1 to 65535.
 * @property username The username the proxy asks for, or `null` when it asks for none. Its password
 *   comes from the environment, as [ServerSecrets.outboundProxyPassword], never from this file.
 * @property bypassHosts The hosts reached directly: a host name or IP address, `*.` and a domain
 *   for every name in it, or `*` for every host.
 */
data class OutboundProxyConfig(
	val host: String,
	val port: Int,
	val username: String? = null,
	val bypassHosts: List<String> = emptyList(),
) {

	/**
	 * This proxy as the data loaders take it, with [password] held in memory only, as
	 * [HttpProxyConfig.runtimePassword], since the server reads no credential store for it.
	 */
	fun toHttpProxyConfig(password: Sensitive<String>?): HttpProxyConfig = HttpProxyConfig(
		host = host,
		port = port,
		username = username,
		bypassHosts = bypassHosts,
		runtimePassword = password,
	)
}

/**
 * This configuration with [proxy], the `outboundProxy` block of `server.yml`, as its global proxy,
 * its password [password], or with no proxy when [proxy] is `null`. The server's online requests
 * take their proxy from the global settings, which `signing.yml` cannot set.
 */
fun AppConfig.withOutboundProxy(proxy: OutboundProxyConfig?, password: Sensitive<String>?): AppConfig =
	copy(global = global.copy(proxy = proxy?.toHttpProxyConfig(password)))
