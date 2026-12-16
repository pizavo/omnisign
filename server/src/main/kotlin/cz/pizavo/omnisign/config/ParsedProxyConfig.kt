package cz.pizavo.omnisign.config

/**
 * Result of [validateProxyConfig].
 *
 * @property enabled Whether reverse-proxy mode is active. Mirrors [ProxyConfig.enabled]
 *   but is `false` when [ProxyConfig] itself was `null`.
 * @property trustedProxies The parsed trusted-proxy entries. Empty when [enabled] is
 *   `false`. Pass through to [cz.pizavo.omnisign.plugins.configureForwardedHeaders] so
 *   the request-time check operates on already-parsed entries.
 */
data class ParsedProxyConfig(
	val enabled: Boolean,
	val trustedProxies: List<TrustedProxy>,
)
