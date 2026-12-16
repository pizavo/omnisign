package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.branding.PRODUCT_NAME
import cz.pizavo.omnisign.config.HstsConfig
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.response.*

/**
 * Install Ktor [DefaultHeaders] plugin that appends standard security response headers to
 * every response.
 *
 * Header set:
 * - `X-Content-Type-Options: nosniff` — prevents MIME-type sniffing in browsers.
 * - `X-Frame-Options: DENY` — disables framing (clickjacking protection).
 * - `Referrer-Policy: strict-origin-when-cross-origin` — limits referrer leakage
 *   across origins.
 * - `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'` — appropriate
 *   for a REST API that never serves HTML; `frame-ancestors 'none'` is the modern
 *   equivalent of `X-Frame-Options: DENY` for CSP-aware browsers.
 * - `Server: OmniSign` ([PRODUCT_NAME]), with no version. Ktor's [DefaultHeaders] adds
 *   `Server: Ktor/<version>` to every response unless its configuration gives the header a
 *   value, and has no way to leave it out, so the server names the product, which the route
 *   paths reveal anyway, and not the framework and its exact version, by which a scanner
 *   could match a deployment to the advisories of that version.
 * - `Strict-Transport-Security` — only added when [hstsConfig] is non-null. The value is
 *   built from [HstsConfig.maxAgeSeconds], [HstsConfig.includeSubDomains], and
 *   [HstsConfig.preload]. Must only be enabled when the server is reachable exclusively
 *   over HTTPS. With [terminatesTls] it goes only on responses sent over TLS, since RFC 6797
 *   forbids it over plain HTTP, which then reaches the server only on the port that redirects
 *   to HTTPS. Behind a reverse proxy every request arrives over plain HTTP from the proxy,
 *   which passes the header on to its clients over TLS, so there it goes on every response.
 *   Like the headers above, it goes out once, also when a response fails and StatusPages
 *   answers in its place.
 *
 * No `X-Powered-By` header by deliberate choice — it was a branding artifact, never a
 * security control. The practical risk of advertising the stack name is small (route
 * paths, the `omnisign` JWT issuer, and `X-OmniSign-Result` already reveal the product
 * to anyone who looks), but the header was also an unambiguous self-identification an
 * operator never opted into, so dropping it is free defense in depth.
 *
 * @param hstsConfig HSTS configuration, or `null` to omit the header entirely.
 * @param terminatesTls `true` when the server terminates TLS itself, beside a plain HTTP port
 *   that only redirects to HTTPS and answers the health check.
 */
fun Application.configureDefaultHeaders(hstsConfig: HstsConfig? = null, terminatesTls: Boolean = false) {
	install(DefaultHeaders) {
		header("X-Content-Type-Options", "nosniff")
		header("X-Frame-Options", "DENY")
		header("Referrer-Policy", "strict-origin-when-cross-origin")
		header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
		header(HttpHeaders.Server, PRODUCT_NAME)
	}
	if (hstsConfig != null) {
		val value = buildHstsValue(hstsConfig)
		install(
			createApplicationPlugin("StrictTransportSecurity") {
				onCallRespond { call, _ ->
					val overTls = !terminatesTls || call.request.local.scheme == "https"
					if (overTls && !call.response.headers.contains(HttpHeaders.StrictTransportSecurity)) {
						call.response.header(HttpHeaders.StrictTransportSecurity, value)
					}
				}
			},
		)
	}
}

/**
 * Build the `Strict-Transport-Security` header value from [config].
 */
private fun buildHstsValue(config: HstsConfig): String = buildString {
	append("max-age=${config.maxAgeSeconds}")
	if (config.includeSubDomains) append("; includeSubDomains")
	if (config.preload) append("; preload")
}
