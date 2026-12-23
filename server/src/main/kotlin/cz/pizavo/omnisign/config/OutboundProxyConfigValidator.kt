package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig

/**
 * Validate the `outboundProxy` block of `server.yml` at server startup.
 *
 * A host with a scheme or a port, or a port outside 1 to 65535, would make every online request
 * fail, and a bypass entry that is neither a host name, `*.` and a domain, nor `*` would never match,
 * so that requests meant to go directly would go through the proxy. A blank username would send the
 * proxy no username at all. Each fails startup instead, with a message that names the key and says
 * what to write.
 *
 * Called from [cz.pizavo.omnisign.moduleWith] alongside the other startup config validators.
 *
 * @param config The `outboundProxy` block, or `null` when `server.yml` has none.
 * @throws IllegalArgumentException When the host, the port, the username or a bypass entry is not
 *   one the proxy settings take.
 */
fun validateOutboundProxyConfig(config: OutboundProxyConfig?) {
	if (config == null) return
	require(HttpProxyConfig.isValidHost(config.host)) {
		"outboundProxy.host '${config.host}' is not a host name or an IP address. Write the proxy's host " +
			"alone, without a scheme such as http:// and without the port, which goes in outboundProxy.port."
	}
	require(HttpProxyConfig.isValidPort(config.port)) {
		"outboundProxy.port is ${config.port}. Set it to the proxy's port, from ${HttpProxyConfig.MIN_PORT} " +
			"to ${HttpProxyConfig.MAX_PORT}."
	}
	require(config.username == null || config.username.isNotBlank()) {
		"outboundProxy.username is blank. Set it to the username the proxy asks for, or remove it when the " +
			"proxy asks for none."
	}
	config.bypassHosts.firstOrNull { !HttpProxyConfig.isValidBypassEntry(it) }?.let { entry ->
		throw IllegalArgumentException(
			"outboundProxy.bypassHosts holds '$entry', which is not a host name, *. and a domain, or *. " +
				"List the hosts reached without the proxy, such as localhost or *.intra.example.com.",
		)
	}
}
