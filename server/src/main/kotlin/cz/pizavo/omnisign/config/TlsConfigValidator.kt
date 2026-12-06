package cz.pizavo.omnisign.config

/**
 * Validate the `tls` block of [serverConfig] at server startup.
 *
 * [TlsConfig.enabledProtocols] must list at least one version, and only versions in
 * [TlsConfig.SUPPORTED_PROTOCOLS]. With an empty list the connector could complete no handshake; a
 * name the JVM does not know, a misspelt one say, would make every connection fail when the connector
 * sets it on the SSL engine; and an older version such as `TLSv1.1` is not one the server offers.
 * Each fails startup instead, with a message that names the versions it accepts.
 *
 * When the server terminates TLS itself, reverse-proxy mode being inactive, it listens on two ports:
 * on [TlsConfig.port] over TLS, and on [ListenConfig.port] for plain HTTP, which only redirects to
 * HTTPS and answers the health check. The two connectors cannot share a port, so equal ports fail
 * startup too, with a message that names both fields. Behind a proxy no TLS connector is opened, and
 * the ports may be equal.
 *
 * Called from [cz.pizavo.omnisign.moduleWith] alongside the other startup config validators, so a bad
 * block fails startup before the connectors bind their ports.
 *
 * @param serverConfig The parsed `server.yml`; nothing is checked when it has no `tls` block.
 * @throws IllegalArgumentException When [TlsConfig.enabledProtocols] is empty or lists a version that
 *   [TlsConfig.SUPPORTED_PROTOCOLS] does not, or when the server terminates TLS itself on the port
 *   [ListenConfig.port] names.
 */
fun validateTlsConfig(serverConfig: ServerConfig) {
	val tls = serverConfig.tls ?: return
	val accepted = TlsConfig.SUPPORTED_PROTOCOLS.joinToString(" and ")
	require(tls.enabledProtocols.isNotEmpty()) {
		"tls.enabledProtocols is empty: list $accepted, or one of them, or omit the field to offer both."
	}
	val unsupported = tls.enabledProtocols.filterNot { it in TlsConfig.SUPPORTED_PROTOCOLS }
	require(unsupported.isEmpty()) {
		"tls.enabledProtocols lists ${unsupported.joinToString()}, which the server does not offer: " +
			"list $accepted, or one of them, or omit the field to offer both."
	}
	require(serverConfig.proxy?.enabled == true || tls.port != serverConfig.listen.port) {
		"tls.port and listen.port are both ${tls.port}. With a tls block the server listens on both: over " +
			"TLS on tls.port, and for plain HTTP on listen.port, which redirects to HTTPS and answers the " +
			"health check. Give them different ports."
	}
}
