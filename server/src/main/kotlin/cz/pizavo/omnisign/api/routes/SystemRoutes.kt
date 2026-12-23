package cz.pizavo.omnisign.api.routes

import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.api.model.responses.CreditsResponse
import cz.pizavo.omnisign.api.model.responses.HealthResponse
import cz.pizavo.omnisign.api.model.responses.creditsResponse
import cz.pizavo.omnisign.auth.AuthenticatedPrincipal
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.legal.ThirdPartyCreditsReader
import cz.pizavo.omnisign.serverReleaseVersion
import io.ktor.http.HttpHeaders
import io.ktor.http.auth.AuthScheme
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.koin.ktor.ext.inject

/** Surface tag under which the generated credits list records what the server distributes. */
private const val SERVER_SURFACE = "server"

/**
 * The path of the health check. When the server terminates TLS itself, it is the one path answered over
 * plain HTTP as well, where [cz.pizavo.omnisign.plugins.configureHttpsRedirect] redirects every other
 * request to HTTPS, so that a probe such as the container image's `HEALTHCHECK` needs no TLS.
 */
internal const val HEALTH_PATH: String = "/api/v1/health"

/**
 * Mount system routes: health check, server info, capabilities discovery, and third-party credits.
 *
 * All three routes are always public regardless of authentication configuration.
 *
 * - `GET /api/v1/health` — returns [HealthResponse] for monitoring probes.
 * - `GET /api/v1/capabilities` — returns [CapabilitiesResponse] describing enabled
 *   operations, available profiles, and upload limits. When
 *   [cz.pizavo.omnisign.config.AuthConfig.enabled] is `true` and the caller has no valid
 *   JWT token, the `profiles` field is returned as an empty list to avoid leaking internal
 *   profile names to unauthenticated callers. Authenticated callers receive the full list.
 *   The `authEnabled` field signals the frontend to redirect to login, and
 *   `corsAllowsCredentials` ([cz.pizavo.omnisign.config.CorsConfig.allowCredentials]) tells the
 *   web app whether it may send its sign-in requests with the browser's cookies. The route checks
 *   the token itself (see [bearerPrincipal]), and a header it cannot use counts as none.
 * - `GET /api/v1/credits` — returns [CreditsResponse] listing every third-party component this
 *   server distributes, with OmniSign's own licence and source location. The desktop and web
 *   apps show that list in a dialog; a server has no interface to show it in, so this endpoint
 *   is how a network user obtains the attributions the weak-copyleft licences require to travel
 *   with the work, and the offer of source the GNU AGPL extends to them. Deliberately not gated
 *   behind authentication, since a duty owed to whoever interacts with the deployment cannot be
 *   conditioned on having an account. A released server links to the source and the notices under
 *   its own release tag, which [serverReleaseVersion] knows.
 *
 * The health and capability responses also carry the deploy-time branding: the operator's optional
 * `organizationName` (from [ServerConfig.organizationName]) and the fixed `poweredBy` OmniSign
 * attribution. The label is normalized (blank → absent) once here and shared by both routes so the
 * two can never drift, letting an API-only deployment surface its identity without a web frontend.
 *
 * The health response's `version` is the `Implementation-Version` that the build writes into the
 * manifest of the server's JAR, read through a class of OmniSign's own: the handler's receiver is
 * Ktor's, whose package would report Ktor's version wherever the libraries keep their own JARs.
 * The server reports `dev` when it runs from compiled classes, as under `gradlew :server:run`.
 */
fun Route.systemRoutes() {
	val serverConfig by inject<ServerConfig>()
	val configRepository by inject<ConfigRepository>()
	val creditsReader by inject<ThirdPartyCreditsReader>()
	val jwtService by inject<JwtSessionService>()
	val organizationName = serverConfig.organizationName?.takeIf { it.isNotBlank() }
	val version = HealthResponse::class.java.`package`?.implementationVersion ?: "dev"

	get(HEALTH_PATH) {
		call.respond(
			HealthResponse(
				version = version,
				organizationName = organizationName,
			),
		)
	}

	get("/api/v1/capabilities") {
		val authEnabled = serverConfig.auth?.enabled == true
		val isAuthenticated = call.request.bearerPrincipal(jwtService) != null
		val appConfig = configRepository.getCurrentConfig()
		call.respond(
			CapabilitiesResponse(
				allowedOperations = serverConfig.operations.allowed.map { it.name },
				profiles = if (authEnabled && !isAuthenticated) emptyList() else appConfig.profiles.keys.toList(),
				maxFileSize = serverConfig.maxFileSize,
				authEnabled = authEnabled,
				organizationName = organizationName,
				corsAllowsCredentials = serverConfig.cors?.allowCredentials == true,
			),
		)
	}

	get("/api/v1/credits") {
		call.respond(creditsResponse(SERVER_SURFACE, serverReleaseVersion(), creditsReader.read(SERVER_SURFACE)))
	}
}

/**
 * The caller whose session token this request carries.
 *
 * @param jwtService Checks the token.
 * @return The caller, or `null` when the request carries no token the server can use: no `Authorization` header, one
 *   of another scheme, such as the `Basic` credentials of a proxy in front, or a token that is malformed, expired or
 *   not this server's, as every token is while authentication is off.
 */
private fun ApplicationRequest.bearerPrincipal(jwtService: JwtSessionService): AuthenticatedPrincipal? =
	headers[HttpHeaders.Authorization]
		?.takeIf { it.startsWith(BEARER_PREFIX, ignoreCase = true) }
		?.let { jwtService.verify(it.drop(BEARER_PREFIX.length).trim()) }

/** What precedes the token in an `Authorization` header; the scheme's name is not case-sensitive. */
private const val BEARER_PREFIX = "${AuthScheme.Bearer} "

