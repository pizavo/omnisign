package cz.pizavo.omnisign.config

/**
 * The line the server logs at startup when reverse-proxy mode leaves the `tls` block of
 * `server.yml` unused, or `null` when there is no such block or the server terminates TLS itself.
 *
 * Behind a proxy the server opens no TLS connector, so it needs neither the keystore nor its
 * passwords, and [ServerSecrets.resolveFromEnv] does not ask for them. The line says so, as an
 * operator who sees the block would expect otherwise. [TlsConfig.hsts] is the one part that still
 * has an effect there, and the line names it when it is set.
 *
 * @param serverConfig The parsed `server.yml`.
 */
fun unusedTlsBlockNotice(serverConfig: ServerConfig): String? {
	val tls = serverConfig.tls ?: return null
	if (serverConfig.proxy?.enabled != true) return null
	val stillUsed = if (tls.hsts != null) ", except for tls.hsts, whose header still goes on every response" else ""
	return "The tls: block of server.yml is unused$stillUsed: with proxy.enabled: true the proxy terminates TLS, " +
		"so the server opens no TLS connector and reads neither the keystore nor its passwords."
}
