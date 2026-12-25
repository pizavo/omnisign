package cz.pizavo.omnisign.config

/**
 * Root server configuration loaded from the `server.yml` file.
 *
 * Every config concept lives under a named block — `listen:` for the network bind,
 * `operations:` for the operation allowlist, plus `tls:` / `proxy:` / `cors:` / `auth:`
 * / `rateLimiting:` / `documentRequests:` / `aia:` / `outboundProxy:` — so the schema is consistent and future
 * field additions land in the right block without reshaping the root.
 *
 * @property listen Network listener: bind host and plain-HTTP port. See [ListenConfig].
 * @property development When `true`, Ktor development mode is activated. This enables
 *   auto-reload and more verbose error pages. Should be `false` in production.
 * @property proxy Reverse-proxy configuration. When `null` or [ProxyConfig.enabled] is
 *   `false`, the server runs in direct-connection mode and ignores `X-Forwarded-*`
 *   headers. When enabled, [ProxyConfig.trusted] must list the IP addresses or CIDR
 *   ranges of the upstream proxies whose forwarded headers are honored; see
 *   [ProxyConfig] for the full validation contract.
 * @property operations Operation-gating: allowed API operations and certificate-alias
 *   allowlist for signing. See [OperationsConfig].
 * @property tls TLS/SSL keystore settings, including optional nested [HstsConfig]. In
 *   reverse-proxy mode the server opens no TLS connector, redirects nothing to HTTPS and needs
 *   neither the keystore nor its passwords, which it logs at startup ([unusedTlsBlockNotice]),
 *   but the block is not wholly ignored: [TlsConfig.hsts] still adds its header to every
 *   response, and startup still checks [TlsConfig.enabledProtocols].
 * @property cors Cross-Origin Resource Sharing configuration.
 * @property rateLimiting Request rate limiting per client for auth and API endpoints ([RateLimitConfig]).
 *   When `null`, rate limiting is disabled.
 * @property documentRequests How many documents the server takes at a time, from one client and in all. See
 *   [DocumentRequestsConfig].
 * @property maxFileSize Maximum upload file size in bytes. Defaults to 100 MB.
 * @property organizationName Optional deploy-time branding label of the operator running this server
 *   (e.g. `"Microsoft"`), surfaced in the `GET /api/v1/health` and `GET /api/v1/capabilities`
 *   responses as `organizationName` alongside the fixed `poweredBy` OmniSign attribution. When `null`
 *   or blank, no operator label is published. A web client composes it with its own frontend-deployer
 *   label and the OmniSign name into the displayed title, so an API-only deployment still surfaces its
 *   identity.
 * @property auth SSO authentication configuration. When `null`, no authentication plugin
 *   is installed. Set [AuthConfig.enabled] to `true` within this block to enforce JWT
 *   authentication on all operational routes.
 * @property signingConfigFile Path to the provider-authored signing/validation policy file
 *   (`signing.yml`, or a `.json` equivalent) loaded read-only at startup by
 *   [cz.pizavo.omnisign.config.SigningConfigLoader]. When `null`, the server runs with
 *   built-in signing defaults and no profiles; the home-directory config file is never read.
 *   Holds everything about how the server signs and validates so this file stays focused on
 *   exposure and security.
 * @property trustStoreDir Filesystem path to the server's persistent, writable trust directory,
 *   reconciled at boot from the `signing.yml` `trustedCertificates` references. Should be a volume
 *   separate from the read-only policy and source cert files. When `null`, a `trusted-certs`
 *   directory in the server's working directory is used.
 * @property aia Where the server may download missing issuer certificates from. By default it
 *   blocks internal addresses. See [AiaConfig].
 * @property outboundProxy The HTTP proxy the server's online requests go through. When `null`, they
 *   follow the Java system properties that name a proxy. See [OutboundProxyConfig].
 */
data class ServerConfig(
	val listen: ListenConfig = ListenConfig(),
	val development: Boolean = false,
	val proxy: ProxyConfig? = null,
	val operations: OperationsConfig = OperationsConfig(),
	val tls: TlsConfig? = null,
	val cors: CorsConfig? = null,
	val rateLimiting: RateLimitConfig? = null,
	val documentRequests: DocumentRequestsConfig = DocumentRequestsConfig(),
	val maxFileSize: Long = 100L * 1024 * 1024,
	val organizationName: String? = null,
	val auth: AuthConfig? = null,
	val signingConfigFile: String? = null,
	val trustStoreDir: String? = null,
	val aia: AiaConfig = AiaConfig(),
	val outboundProxy: OutboundProxyConfig? = null,
)
