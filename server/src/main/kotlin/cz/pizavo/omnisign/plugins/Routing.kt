package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.routes.*
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.RateLimitConfig
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.routing.*

/**
 * Install all API route groups into the Ktor routing tree.
 *
 * When [authConfig] is non-null and [AuthConfig.enabled] is `true`, all operational routes
 * (sign, validate, timestamp, certificates, config) are wrapped in an
 * `authenticate(jwt-api)` block that requires a valid JWT Bearer token.
 * The system routes (health, capabilities, credits) and the `/auth/\**` routes stay reachable
 * without a token regardless, except `GET /auth/session`, which always requires one. The system
 * routes sit outside every `authenticate` block, an optional one included, because that would still
 * answer `401` to a header the server cannot use, such as an expired token or the `Basic`
 * credentials of a proxy in front.
 *
 * When [rateLimitConfig] is non-null (i.e. [configureRateLimiting] has been installed),
 * auth routes are wrapped in [AUTH_RATE_LIMIT_NAME], and the sign-out route ([logoutRoute]) and
 * operational routes in [API_RATE_LIMIT_NAME]: sign-ins and refreshes spend the `auth` zone's
 * small quota, and a sign-out it turned away would leave alive a session its user meant to end.
 * System routes are not rate-limited.
 *
 * @param authConfig Root authentication configuration, or `null` when the server configuration has
 *   none. The operational routes require a JWT only while it sets `enabled: true`.
 * @param rateLimitConfig Rate limit configuration, or `null` when rate limiting is disabled.
 * @param secureCookies Whether the refresh cookie the auth routes set carries `Secure`; `true`
 *   whenever the deployment terminates TLS itself or sits behind a TLS-terminating proxy.
 */
fun Application.configureRouting(
	authConfig: AuthConfig? = null,
	rateLimitConfig: RateLimitConfig? = null,
	secureCookies: Boolean = false,
) {
	val rateLimitEnabled = rateLimitConfig != null
	val authEnabled = authConfig?.enabled == true
	routing {
		systemRoutes()

		rateLimitedIf(AUTH_RATE_LIMIT_NAME, rateLimitEnabled) {
			authRoutes(authConfig, secureCookies)
		}

		rateLimitedIf(API_RATE_LIMIT_NAME, rateLimitEnabled) {
			logoutRoute(authEnabled, secureCookies)
			if (authEnabled) {
				authenticate(JwtSessionService.AUTH_NAME_JWT) {
					configRoutes()
					certificateRoutes()
					signingRoutes()
					validationRoutes()
					timestampRoutes()
				}
			} else {
				configRoutes()
				certificateRoutes()
				signingRoutes()
				validationRoutes()
				timestampRoutes()
			}
		}
	}
}

