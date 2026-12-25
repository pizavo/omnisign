package cz.pizavo.omnisign.api.routes

import cz.pizavo.omnisign.api.model.requests.ExchangeCodeRequest
import cz.pizavo.omnisign.api.model.requests.RefreshTokenRequest
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.api.model.responses.SessionResponse
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.api.receiveJsonOrNull
import cz.pizavo.omnisign.auth.*
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SessionConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import cz.pizavo.omnisign.plugins.NoStore
import cz.pizavo.omnisign.plugins.failedLoginReturn
import cz.pizavo.omnisign.plugins.loginCallbackFilter
import cz.pizavo.omnisign.plugins.loginReturnFilter
import cz.pizavo.omnisign.plugins.refuseReturnTo
import cz.pizavo.omnisign.plugins.requestedLoginHandoff
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.*
import io.ktor.server.application.install
import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import org.koin.ktor.ext.inject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * Mount authentication routes under `/auth`.
 *
 * ### Routes
 *
 * - `GET /auth/login` — returns [LoginOptionsResponse] listing all active providers and
 *   their login URLs. The browser or web UI should redirect to `loginUrl` of the chosen entry.
 *   Answers `503 AUTH_NOT_CONFIGURED` when authentication is off or lists no provider.
 *
 * - `GET /auth/redirect/{provider}` — OIDC providers only. Carries no handler body: the
 *   enclosing `authenticate("oidc-{provider}") { }` block makes Ktor's OAuth provider issue
 *   a `302` to the IdP's authorization endpoint, appending `state` and (when
 *   [OidcProviderConfig.pkce] is enabled) the PKCE `code_challenge`, and setting the cookie that
 *   ties the login to this browser (see [cz.pizavo.omnisign.auth.setLoginFlowCookie]).
 *
 *   A browser app additionally passes `?returnTo=…&handoffChallenge=…` here to ask for the
 *   hand-off described below; [cz.pizavo.omnisign.plugins.configureAuthentication] parks them
 *   against this flow's `state`. A `returnTo` that `auth.allowedRedirectUris` does not list is
 *   refused here already, with the callback's `400 REDIRECT_URI_NOT_ALLOWED` (see
 *   [loginReturnFilter]). When the login cannot be started, because the database cannot be written
 *   for example, the browser of such an app goes back to it with [LoginRefusal.OAUTH_FAILED], as
 *   from the callback (see [failedLoginReturn]).
 *
 * - `GET /auth/callback/{provider}` — OAuth2 authorization-code callback for OIDC providers.
 *   The answer is `401 OAUTH_FAILED` before this handler runs, without exchanging the code, when
 *   the `state` is not one this server issued within the login flow's lifetime or the browser
 *   lacks the cookie the redirect set for it, so a login completes only in the browser that
 *   started it. So it is when the request brings no `state` at all, or neither a `code` nor an
 *   `error`, for which Ktor would start a new login (see [loginCallbackFilter]). A code the identity
 *   provider refuses ends the login too, rather than sending the browser there for another (see
 *   [cz.pizavo.omnisign.plugins.configureAuthentication]). The handler resolves the user
 *   identity, preferring the address the verified id_token names (see [withIdToken]), or for
 *   GitHub under a concrete list one from the account's email list (see [chooseLoginEmail]),
 *   and checks it against the provider's policy: `403 DOMAIN_NOT_ALLOWED`
 *   for an address outside `allowedEmailDomains`, `403 EMAIL_NOT_VERIFIED` under a concrete
 *   list for one the IdP does not vouch for (see [isEmailVerificationAccepted]), and
 *   `403 CLAIMS_NOT_SATISFIED` for unmet `requiredClaims`. It then mints **both** a
 *   short-lived JWT access token and a long-lived opaque refresh token (persisted in the
 *   [RefreshTokenStore]).
 *
 *   How it answers depends on who asked. A plain hit — an API client or an operator testing
 *   the flow by hand — gets [TokenResponse] as JSON, and no refresh cookie: a browser gets that
 *   cookie only from `/auth/exchange` and `/auth/refresh`, which the app calls with script, and
 *   never from an address a link can lead it to. A hit that
 *   began with a `returnTo` gets a `302` back to that page carrying a single-use hand-off
 *   code, because a single-page app cannot read a JSON body the browser navigated to. The
 *   tokens themselves are deliberately not what travels: a URL is logged, remembered, and
 *   passed on in `Referer`, so what travels is a code that is worthless without the verifier
 *   the app kept, and the app trades it at `/auth/exchange`. `returnTo` must match
 *   `auth.allowedRedirectUris` exactly or the login is refused with
 *   `400 REDIRECT_URI_NOT_ALLOWED` — see [isRedirectUriAllowed] for why nothing looser will do.
 *
 *   A refused login is answered the same two ways. When it began with a `returnTo` the list
 *   holds, the browser goes back there with the refusal's code in the query parameter
 *   [LoginRefusal.PARAMETER], and no hand-off code; otherwise the answer is an [ApiError] with
 *   the statuses named above, `401` for every other refusal. The parked login is used up either
 *   way. A callback whose `state` or login cookie is refused is never sent back, because
 *   nobody knows whose login it is.
 *
 *   The sessions database holds a user's ID, address and name only up to a length. A longer name is
 *   shortened (see [shortenedDisplayName]), but a longer ID or address refuses the login with
 *   `401 USERINFO_FAILED` (see [tooLongToStore]). An exception nobody foresaw sends the browser of a
 *   login that is to return to an app back as a refusal does, with [LoginRefusal.OAUTH_FAILED] (see
 *   [failedLoginReturn]), and is a `500 INTERNAL_ERROR` for everybody else.
 *
 *   The OIDC callback sits inside an `authenticate("oidc-{provider}") { }` block of the same
 *   provider as its `/auth/redirect/{provider}` counterpart. That is load-bearing rather than
 *   stylistic: Ktor runs the OAuth token exchange only for routes enclosed by such a block, so a
 *   callback mounted outside it would always observe a `null`
 *   [OAuthAccessTokenResponse.OAuth2][io.ktor.server.auth.OAuthAccessTokenResponse.OAuth2]
 *   principal and reject every login with `401 OAUTH_FAILED`.
 *
 * - `POST /auth/exchange` — accepts an [ExchangeCodeRequest] and redeems a hand-off code for
 *   a real session, answering with the same [TokenResponse] as the callback's JSON branch and
 *   setting the refresh cookie as well. Rejects with
 *   `401 INVALID_HANDOFF_CODE` when the code is unknown / expired / already-redeemed / not
 *   bound to the presented verifier, `401 SESSION_EXPIRED` when the session is over before the
 *   code is redeemed, `400 MISSING_HANDOFF_CODE` on a malformed body, and
 *   `503 AUTH_NOT_CONFIGURED` when authentication is off.
 *
 * - `GET /auth/session` — returns [SessionResponse] for the caller identified by a valid
 *   JWT Bearer token, or `401 Unauthorized` when no valid token is present.
 *
 * - `POST /auth/refresh` — atomically exchanges the refresh token for its successor (single-use
 *   rotation) and mints a fresh access token, preserving the original `auth_time`. The
 *   token is taken from a [RefreshTokenRequest] body when present, otherwise from the
 *   refresh cookie (see [refreshCookieName]): an API client has only the body, and a browser app that
 *   has just been reloaded has only the cookie, since its in-memory copy died with the page.
 *   The refresh cookie of server 2.1.0 or older does not count over a secure connection, and is
 *   cleared where it arrives (see [clearOutdatedRefreshCookie]).
 *   A used token that comes back ends its whole login, with the exceptions
 *   [RefreshTokenStore.rotate] describes; the answer is the same either way. It leaves the cookie
 *   alone: another tab may have refreshed in the same moment, and the browser would then drop the
 *   cookie that tab has just been given. After a login that is over, the browser therefore keeps a
 *   cookie that opens nothing, until the next sign-in replaces it or the browser is closed.
 *   Rejects with `401 INVALID_REFRESH_TOKEN` when the token is unknown / expired /
 *   already used, which includes every token of a session older than
 *   [SessionConfig.maxSessionSeconds], `401 SESSION_EXPIRED` when such a session's token was
 *   issued to outlive it (see [respondWithTokens]), which also clears the cookie if the token came
 *   from it, `400 MISSING_REFRESH_TOKEN` when neither channel carries one, `503 AUTH_NOT_CONFIGURED`
 *   when authentication is off.
 *
 * `POST /auth/logout` is mounted by [logoutRoute] instead, so that the routing can count it against
 * another rate-limit zone.
 *
 * `/auth/login`, `/auth/refresh`, `/auth/exchange`, and the callbacks are mounted outside the
 * JWT guard so clients can authenticate without a JWT, as is [logoutRoute]'s `/auth/logout`, so
 * that they can end their session without one. `/auth/session` is the only route that requires a
 * valid Bearer JWT.
 *
 * Authentication is off when [config] is `null` or sets `enabled: false`. The server then holds
 * no JWT secret and can issue no session, so no provider's redirect or callback is mounted, and
 * `/auth/login`, `/auth/refresh` and `/auth/exchange` answer `503 AUTH_NOT_CONFIGURED` before
 * reading the request, which leaves a refresh token or hand-off code sent to them unspent.
 *
 * A body that does not arrive in time is answered with `408 REQUEST_TOO_SLOW`, not as a missing one (see
 * [receiveJsonOrNull]), and no refresh token or hand-off code is used up for it.
 *
 * Every answer of these routes, errors included, is sent with `Cache-Control: no-store` (see [NoStore]).
 *
 * @param config Root authentication configuration, or `null` when the server configuration has
 *   none.
 * @param secureCookies Whether the refresh cookie is marked `Secure`, and its name then starts with
 *   `__Host-`; `true` whenever the deployment terminates TLS itself or sits behind a proxy that does.
 */
fun Route.authRoutes(config: AuthConfig?, secureCookies: Boolean = false) {
    val jwtService by inject<JwtSessionService>()
    val discoveryService by inject<OidcDiscoveryService>()
    val userInfoService by inject<OidcUserInfoService>()
    val idTokenVerifier by inject<IdTokenVerifier>()
    val refreshTokenStore by inject<RefreshTokenStore>()
    val loginRequestStore by inject<LoginRequestStore>()
    val handoffCodeStore by inject<HandoffCodeStore>()

    route("/auth") {
        install(NoStore)

        get("/login") {
            if (config == null || !config.enabled || config.providers.isEmpty()) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ApiError(
                        error = "AUTH_NOT_CONFIGURED",
                        message = "Authentication is not configured on this server",
                    ),
                )
                return@get
            }

            val providers = config.providers.filterIsInstance<OidcProviderConfig>().map { provider ->
                LoginOptionsResponse.ProviderInfo(
                    name = provider.name,
                    displayName = provider.displayName,
                    type = "oidc",
                    loginUrl = "/auth/redirect/${provider.name}",
                )
            }
            call.respond(LoginOptionsResponse(providers))
        }

        config?.takeIf { it.enabled }?.providers?.filterIsInstance<OidcProviderConfig>()?.forEach { provider ->
            val oidcAuthName = "${JwtSessionService.AUTH_NAME_OIDC_PREFIX}${provider.name}"

            route("/redirect/${provider.name}") {
                install(loginReturnFilter(config.allowedRedirectUris))
                install(failedLoginReturn(provider.name, config.allowedRedirectUris) { requestedLoginHandoff() })
                authenticate(oidcAuthName) { get { } }
            }

            route("/callback/${provider.name}") {
                install(loginCallbackFilter(provider.name))
                install(
                    failedLoginReturn(provider.name, config.allowedRedirectUris) {
                        takeLoginRequest(loginRequestStore)
                    },
                )
                authenticate(oidcAuthName) {
                    get {
                        val loginRequest = call.takeLoginRequest(loginRequestStore)
                        val oauthPrincipal = call.principal<OAuthAccessTokenResponse.OAuth2>()
                        if (oauthPrincipal == null) {
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Unauthorized,
                                LoginRefusal.OAUTH_FAILED,
                                "OAuth2 authorization failed for provider '${provider.name}'",
                            )
                            return@get
                        }

                        val shouldVerifyIdToken =
                            provider.verifyIdToken && provider.preset?.requiresManualUrls != true
                        val verifiedIdToken: VerifiedIdToken? = if (shouldVerifyIdToken) {
                            val idTokenString = oauthPrincipal.extraParameters["id_token"]
                            if (idTokenString.isNullOrBlank()) {
                                call.refuseLogin(
                                    loginRequest,
                                    config,
                                    HttpStatusCode.Unauthorized,
                                    LoginRefusal.ID_TOKEN_MISSING,
                                    "Provider '${provider.name}' did not return an id_token. " +
                                        "Either the IdP is not OIDC-compliant or the `openid` scope was rejected; " +
                                        "set verifyIdToken: false in server.yml for non-OIDC providers.",
                                )
                                return@get
                            }
                            try {
                                idTokenVerifier.verify(provider, idTokenString)
                            } catch (e: IdTokenVerificationException) {
                                val proxyFailure = e.outboundProxyFailure()
                                if (proxyFailure != null) {
                                    call.refuseLoginAtProxy(loginRequest, config, provider.name, proxyFailure)
                                    return@get
                                }
                                logger.warn(e) { "id_token verification failed for provider '${provider.name}'" }
                                call.refuseLogin(
                                    loginRequest,
                                    config,
                                    HttpStatusCode.Unauthorized,
                                    LoginRefusal.ID_TOKEN_INVALID,
                                    "id_token from provider '${provider.name}' failed verification: ${e.message}",
                                )
                                return@get
                            }
                        } else {
                            null
                        }

                        val result = try {
                            resolvePrincipalFromOidc(
                                provider = provider,
                                oauthToken = oauthPrincipal,
                                verifiedIdToken = verifiedIdToken,
                                discoveryService = discoveryService,
                                userInfoService = userInfoService,
                            )
                        } catch (e: OutboundProxyException) {
                            call.refuseLoginAtProxy(loginRequest, config, provider.name, e.message.orEmpty())
                            return@get
                        }

                        if (result == null) {
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Unauthorized,
                                LoginRefusal.USERINFO_FAILED,
                                "Could not resolve user identity from provider '${provider.name}'",
                            )
                            return@get
                        }

                        if (verifiedIdToken != null && verifiedIdToken.subject != result.principal.userId) {
                            logger.warn {
                                "id_token sub ('${verifiedIdToken.subject}') does not match UserInfo sub " +
                                    "('${result.principal.userId}') for provider '${provider.name}' — possible " +
                                    "UserInfo substitution or IdP misconfiguration"
                            }
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Unauthorized,
                                LoginRefusal.ID_TOKEN_SUB_MISMATCH,
                                "id_token subject does not match UserInfo subject; " +
                                    "rejecting the login to avoid trusting a substituted identity.",
                            )
                            return@get
                        }

                        val identity = result.withIdToken(verifiedIdToken)

                        val tooLong = identity.principal.tooLongToStore()
                        if (tooLong != null) {
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Unauthorized,
                                LoginRefusal.USERINFO_FAILED,
                                "Provider '${provider.name}' gave the user $tooLong, " +
                                    "which this server does not store.",
                            )
                            return@get
                        }

                        if (!isEmailDomainAllowed(identity.principal.email, provider.allowedEmailDomains)) {
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Forbidden,
                                LoginRefusal.DOMAIN_NOT_ALLOWED,
                                "Your account domain is not permitted to access this server.",
                            )
                            return@get
                        }

                        if (!isEmailVerificationAccepted(
                                identity.emailVerified,
                                provider.allowedEmailDomains,
                                provider.assumeEmailVerified,
                            )
                        ) {
                            logger.warn { unverifiedEmailHint(provider, identity.emailVerified) }
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Forbidden,
                                LoginRefusal.EMAIL_NOT_VERIFIED,
                                "Your identity provider has not verified your email address, " +
                                    "which this server requires.",
                            )
                            return@get
                        }

                        if (!areRequiredClaimsSatisfied(identity.claims, provider.requiredClaims)) {
                            call.refuseLogin(
                                loginRequest,
                                config,
                                HttpStatusCode.Forbidden,
                                LoginRefusal.CLAIMS_NOT_SATISFIED,
                                "Your account does not satisfy the required claim constraints for this server.",
                            )
                            return@get
                        }

                        if (loginRequest == null) {
                            respondWithTokens(
                                call, identity.principal, jwtService, refreshTokenStore,
                                config.session, refreshCookie = false, secureCookies = secureCookies,
                            )
                            return@get
                        }

                        if (!isRedirectUriAllowed(loginRequest.returnTo, config.allowedRedirectUris)) {
                            call.refuseReturnTo(loginRequest.returnTo)
                            return@get
                        }

                        val handoffCode = handoffCodeStore.issue(
                            principal = identity.principal,
                            handoffChallenge = loginRequest.handoffChallenge,
                            ttl = HANDOFF_CODE_TTL,
                        )
                        call.respondRedirect(appendHandoffCode(loginRequest.returnTo, handoffCode))
                    }
                }
            }
        }

        authenticate(JwtSessionService.AUTH_NAME_JWT) {
            get("/session") {
                val principal = call.principal<AuthenticatedPrincipal>()
                    ?: run {
                        call.respond(
                            HttpStatusCode.Unauthorized,
                            ApiError(error = "UNAUTHENTICATED", message = "No valid session token"),
                        )
                        return@get
                    }

                call.respond(
                    SessionResponse(
                        userId = principal.userId,
                        email = principal.email,
                        displayName = principal.displayName,
                        providerName = principal.providerName,
                    ),
                )
            }
        }

        post("/refresh") {
            if (config == null || !config.enabled) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ApiError(
                        error = "AUTH_NOT_CONFIGURED",
                        message = "Authentication is not configured on this server",
                    ),
                )
                return@post
            }

            call.clearOutdatedRefreshCookie(secureCookies)
            val bodyToken = call.receiveJsonOrNull<RefreshTokenRequest>()?.refreshToken?.takeIf { it.isNotBlank() }
            val cookieToken = call.refreshCookie(secureCookies)
            val presentedToken = bodyToken ?: cookieToken
            if (presentedToken == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError(
                        error = "MISSING_REFRESH_TOKEN",
                        message = "Send the refresh token as a JSON body with a non-empty `refreshToken` " +
                            "field, or as the `${refreshCookieName(secureCookies)}` cookie.",
                    ),
                )
                return@post
            }

            val rotated = refreshTokenStore.rotate(presentedToken, cookieToken) { principal ->
                config.session.refreshTokenTtl(principal).takeIf { it.isPositive() }
            }
            if (rotated == null) {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    ApiError(
                        error = "INVALID_REFRESH_TOKEN",
                        message = "Refresh token is unknown, expired, or has already been used. Re-authenticate via the identity provider.",
                    ),
                )
                return@post
            }

            if (rotated.successor == null) {
                if (bodyToken == null) {
                    call.response.clearRefreshCookie(secureCookies)
                }
                call.respondSessionExpired(config.session)
                return@post
            }

            respondWithTokens(
                call, rotated.principal, jwtService, refreshTokenStore, config.session,
                refreshCookie = true, secureCookies = secureCookies, successor = rotated.successor,
            )
        }

        post("/exchange") {
            if (config == null || !config.enabled) {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ApiError(
                        error = "AUTH_NOT_CONFIGURED",
                        message = "Authentication is not configured on this server",
                    ),
                )
                return@post
            }

            val request = call.receiveJsonOrNull<ExchangeCodeRequest>()
            if (request == null || request.code.isBlank() || request.codeVerifier.isBlank()) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError(
                        error = "MISSING_HANDOFF_CODE",
                        message = "Request body must be a JSON object with non-empty `code` and " +
                            "`codeVerifier` fields.",
                    ),
                )
                return@post
            }

            val principal = handoffCodeStore.consume(request.code, request.codeVerifier)
            if (principal == null) {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    ApiError(
                        error = "INVALID_HANDOFF_CODE",
                        message = "Hand-off code is unknown, expired, already redeemed, or was not " +
                            "issued to the client presenting it. Start the login again.",
                    ),
                )
                return@post
            }

            respondWithTokens(
                call, principal, jwtService, refreshTokenStore, config.session,
                refreshCookie = true, secureCookies = secureCookies,
            )
        }
    }
}

/**
 * Mount `POST /auth/logout`, which [authRoutes] leaves out so that the routing can count it against
 * the `api` rate-limit zone rather than `auth`.
 *
 * Accepts a [RefreshTokenRequest] body, deletes every refresh token of that token's login from the
 * store, and clears the refresh cookie. The token may be one that has been used, such as the copy a
 * browser tab holds after another tab has refreshed. Idempotent — returns `204 No Content` whether or
 * not the body names such a token. Only a body that does not arrive in time is answered otherwise, with
 * `408 REQUEST_TOO_SLOW`, since the client would take a `204` for the end of its session. Takes the
 * token from the body, not the cookie: a browser sends the cookie here too, but `/auth/refresh` is the
 * one route that reads it (see [setRefreshCookie]). A client still holding its refresh token — an API
 * client, or a browser tab that has not been reloaded since its last issue/refresh — revokes
 * server-side and clears its cookie in one call. A browser reloaded since its last refresh has lost the
 * in-memory token and can only clear its own cookie; that login's refresh tokens then linger until they
 * expire. Closing that gap is a client concern (refresh first, then log out with the fresh token), not
 * a server one.
 *
 * No JWT is required, so that a client whose access token has expired can still end its session.
 * The `auth` zone's small quota is spent by sign-ins and refreshes, and is shared by everyone
 * behind one address, so a sign-out counted against it could be turned away with `429`, leaving
 * alive a session its user meant to end.
 *
 * While authentication is off, the server issues no refresh token and accepts none, so it deletes none either: the
 * answer is the same, and the sessions database is not opened, which would also create one where there is none.
 *
 * @param authEnabled Whether the server's configuration turns authentication on.
 * @param secureCookies Whether the refresh cookie is marked `Secure`, as [authRoutes] sets it; the
 *   cookie that clears it has to match.
 */
fun Route.logoutRoute(authEnabled: Boolean, secureCookies: Boolean = false) {
    val refreshTokenStore by inject<RefreshTokenStore>()

    route("/auth/logout") {
        install(NoStore)

        post {
            val request = call.receiveJsonOrNull<RefreshTokenRequest>()
            if (authEnabled && request != null && request.refreshToken.isNotBlank()) {
                refreshTokenStore.deleteLogin(request.refreshToken)
            }
            call.response.clearRefreshCookie(secureCookies)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/**
 * Refuse a login at the callback: send the browser back to the app that started it with [refusal]'s code (see
 * [returnRefusedLogin]), or answer with an [ApiError] when there is no such app or the server may not return to it.
 *
 * [message] often tells the operator what to change, so when the browser goes back to the app without it, it goes to
 * the log instead.
 *
 * @param loginRequest What the app asked for when it started the login, or `null` for a login without a hand-off.
 * @param config Names the pages a login may return to.
 * @param status The status of the [ApiError].
 * @param refusal Why the login is refused.
 * @param message The message of the [ApiError].
 */
private suspend fun RoutingCall.refuseLogin(
    loginRequest: LoginRequest?,
    config: AuthConfig,
    status: HttpStatusCode,
    refusal: LoginRefusal,
    message: String,
) {
    if (returnRefusedLogin(loginRequest, refusal, config.allowedRedirectUris)) {
        logger.info { "Refused a login with ${refusal.name}: $message" }
    } else {
        respond(status, ApiError(error = refusal.name, message = message))
    }
}

/**
 * Refuse a login at the callback because the server's request for the provider's keys or for its user did not get
 * through the outbound proxy, and log what failed there (see [outboundProxyFailureWarning]). The provider had no part
 * in it, so the refusal is not one of those that blame it.
 *
 * @param loginRequest What the app asked for when it started the login, or `null` for a login without a hand-off.
 * @param config Names the pages a login may return to.
 * @param providerName The provider's configured name, for the log.
 * @param failure What went wrong at which proxy.
 */
private suspend fun RoutingCall.refuseLoginAtProxy(
    loginRequest: LoginRequest?,
    config: AuthConfig,
    providerName: String,
    failure: String,
) {
    logger.warn { outboundProxyFailureWarning(providerName, failure) }
    refuseLogin(
        loginRequest,
        config,
        HttpStatusCode.Unauthorized,
        LoginRefusal.PROXY_FAILED,
        OUTBOUND_PROXY_FAILURE_MESSAGE,
    )
}

/**
 * Fetch OIDC user claims and map them to an [OidcAuthResult].
 *
 * Uses the [OidcDiscoveryService] to find the UserInfo endpoint, then calls
 * [OidcUserInfoService.fetchRawClaims] with the access token from [oauthToken]. Any status
 * but a success is a failure, whatever the body says.
 * Falls back to the GitHub user API for providers with [SsoProviderPreset.GITHUB].
 * The raw [JsonObject][kotlinx.serialization.json.JsonObject] claims are
 * preserved in [OidcAuthResult] so that post-login filters such as
 * [areRequiredClaimsSatisfied] can inspect provider-specific attributes.
 *
 * A provider whose discovery document names no UserInfo endpoint, as Apple's does not, is
 * read from the claims of [verifiedIdToken] instead, the same way, so its `sub` is the user, and
 * the token's claims are what [areRequiredClaimsSatisfied] judges. Without a verified token,
 * which the startup check requires for such a provider, nothing identifies the user.
 *
 * The result also says whether the IdP vouches for the address: the UserInfo
 * `email_verified` claim, or for GitHub the account's email list, read only when a concrete
 * `allowedEmailDomains` list will ask (see [isEmailVerificationAccepted]). A GitHub login then
 * also takes its address from that list, private addresses included: the one in the domains
 * that [chooseLoginEmail] picks replaces the public profile address. When the list cannot be
 * read or holds no address in the domains, the public profile address is judged, with no flag.
 *
 * A cancelled call is rethrown rather than reported as an IdP failure.
 *
 * @param verifiedIdToken The login's verified id_token, or `null` when it was not verified.
 * @return The resolved [OidcAuthResult], or `null` on failure.
 * @throws OutboundProxyException when a request did not get through the server's outbound proxy, which is no failure
 *   of the IdP.
 */
private suspend fun resolvePrincipalFromOidc(
    provider: OidcProviderConfig,
    oauthToken: OAuthAccessTokenResponse.OAuth2,
    verifiedIdToken: VerifiedIdToken?,
    discoveryService: OidcDiscoveryService,
    userInfoService: OidcUserInfoService,
): OidcAuthResult? {
    return try {
        val userInfoUrl = if (provider.preset == SsoProviderPreset.GITHUB) {
            OidcDiscoveryService.GITHUB_USER_API_URL
        } else {
            val doc = discoveryService.discover(provider)
            doc.userInfoEndpoint ?: return verifiedIdToken?.let { token ->
                OidcAuthResult(
                    principal = userInfoService.toPrincipal(token.claims, provider),
                    claims = token.claims,
                    emailVerified = token.emailVerified,
                )
            } ?: null.also {
                logger.warn {
                    "Provider '${provider.name}' discovery document has no userinfo_endpoint, and the " +
                        "login's id_token was not verified, so nothing identifies the user"
                }
            }
        }

        val rawClaims = userInfoService.fetchRawClaims(userInfoUrl, oauthToken.accessToken)
        val principal = userInfoService.toPrincipal(rawClaims, provider)
        when {
            provider.preset != SsoProviderPreset.GITHUB ->
                OidcAuthResult(principal, rawClaims, userInfoService.emailVerified(rawClaims))
            "*" in provider.allowedEmailDomains -> OidcAuthResult(principal, rawClaims, null)
            else -> {
                val listed = userInfoService.fetchGitHubEmails(oauthToken.accessToken)
                    ?.chooseLoginEmail(provider.allowedEmailDomains)
                if (listed == null) {
                    OidcAuthResult(principal, rawClaims, null)
                } else {
                    OidcAuthResult(principal.copy(email = listed.email), rawClaims, listed.verified)
                }
            }
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: OutboundProxyException) {
        throw ex
    } catch (ex: Exception) {
        logger.error(ex) { "Failed to resolve user info for provider '${provider.name}'" }
        null
    }
}

/**
 * Explain to the operator why a login through [provider] was refused for want of a verified
 * address, and what would admit such users.
 *
 * The address itself is left out of the log.
 *
 * @param emailVerified What the IdP said about the address: `false`, or `null` for nothing.
 * @return The log line.
 */
private fun unverifiedEmailHint(provider: OidcProviderConfig, emailVerified: Boolean?): String {
    val refusal = "Refused a login through provider '${provider.name}': "
    if (emailVerified == false) {
        return refusal + "the identity provider marks the address unverified. The user has to " +
            "verify it with the identity provider first."
    }
    val remedy = when (provider.preset) {
        SsoProviderPreset.MICROSOFT ->
            "Add the optional claim xms_edov to the app registration's ID token, and keep " +
                "verifyIdToken on."
        SsoProviderPreset.GITHUB ->
            "Request the user:email scope, so the account's email list can say whether the " +
                "address is verified."
        else ->
            "If every address this provider hands out is trustworthy although it sends no " +
                "email_verified claim, set assumeEmailVerified: true on it."
    }
    return refusal + "the identity provider says nothing about whether the address is " +
        "verified, which allowedEmailDomains requires. " + remedy
}

/**
 * Mint an access token for [principal], and the refresh token of a new login unless [successor]
 * continues one, set the refresh cookie when [refreshCookie] asks for it, and write a
 * [TokenResponse] JSON body to [call].
 *
 * The refresh token is persisted in [refreshTokenStore] for as long as [refreshTokenTtl] says,
 * and the access token is a signed JWT that lasts [SessionConfig.tokenExpirySeconds] or until the
 * session ends (see [JwtSessionService.issue]), so neither outlives the session, and
 * [TokenResponse.expiresIn] says how long the access token really lasts. A token issued before
 * [SessionConfig.maxSessionSeconds] was lowered, or by a version that gave every token its full
 * lifetime, may outlive its session, so `/auth/refresh` and [JwtSessionService.verify] still check
 * the session's age themselves.
 * For a session that is over by now, the answer is `401 SESSION_EXPIRED`, and no token is handed
 * out. When the session ends just after `/auth/refresh` has rotated its token, [successor] is
 * stored already, and the browser's cookie keeps the used token. That is harmless: nobody receives
 * [successor], which expires with the session, and the next refresh with the used token is refused.
 * Every route that starts or continues a session funnels through here — the login callbacks,
 * `/auth/exchange`, and `/auth/refresh`, the last of which passes the principal and the successor
 * returned by [RefreshTokenStore.rotate], the principal's `authTime` being the original SSO
 * authentication instant (preserved across rotation).
 *
 * Wherever a browser app may be the caller, the refresh token goes out through **both**
 * channels, and that is load-bearing rather than belt-and-braces. The two channels serve
 * different clients and different moments:
 *
 * - The **body** is what a non-browser client reads, and what a browser app holds in memory to
 *   refresh with while the page is alive. It is also the only channel that works at all for an
 *   app deployed cross-site from the API, where the cookie will never come back.
 * - The **cookie** is what survives a page reload, which memory does not. It is what lets a
 *   returning user resume a session instead of bouncing through the identity provider again.
 *
 * Because refresh rotates the token, the two copies would diverge the moment only one of them
 * were updated: a browser that refreshed from memory would leave a used token in its cookie
 * and get logged out on its next reload, for no reason it could see. Writing both on every
 * issue keeps them the same value for the client that refreshed. A browser's tabs share the one
 * cookie but each keeps its own copy in memory, so a tab that resumes from the cookie spends the
 * copy held by the tab that refreshed last. That tab's web client then refreshes once more without
 * a body, so this route reads the cookie (see `WebAuthApi.refresh` in the web client). Its first
 * try, with the used token, leaves the login alone because the cookie sent along with it holds the
 * valid successor (see [RefreshTokenStore.rotate]).
 *
 * The callback's JSON answer is the exception and carries the body alone. No browser app reads
 * it, since the app logs in through the hand-off, and a session cookie set on an address a
 * browser can be led to is what login CSRF plants.
 *
 * @param refreshCookie Whether to set the refresh cookie as well: `true` for `/auth/exchange`
 *   and `/auth/refresh`, which the app calls with script, and `false` for the callback's JSON
 *   answer.
 * @param secureCookies Whether the refresh cookie carries `Secure` and the `__Host-` prefix — see
 *   [setRefreshCookie].
 * @param successor The refresh token to hand out, when `/auth/refresh` has rotated one, or `null`
 *   to start a new login with a new one.
 */
private suspend fun respondWithTokens(
    call: RoutingCall,
    principal: AuthenticatedPrincipal,
    jwtService: JwtSessionService,
    refreshTokenStore: RefreshTokenStore,
    sessionConfig: SessionConfig,
    refreshCookie: Boolean,
    secureCookies: Boolean,
    successor: RefreshToken? = null,
) {
    val access = jwtService.issue(principal)
    if (access == null) {
        call.respondSessionExpired(sessionConfig)
        return
    }
    val refresh = successor ?: refreshTokenStore.issue(principal, sessionConfig.refreshTokenTtl(principal))
    if (refreshCookie) call.response.setRefreshCookie(refresh.token, secureCookies)
    call.respond(
        TokenResponse(
            token = access.token,
            refreshToken = refresh.token,
            expiresIn = access.expiresIn,
            user = SessionResponse(
                userId = principal.userId,
                email = principal.email,
                displayName = principal.displayName,
                providerName = principal.providerName,
            ),
        ),
    )
}

/**
 * Answer `401 SESSION_EXPIRED`: the session is over, and only a new sign-in helps.
 *
 * @param config Says how long a session may last.
 */
private suspend fun RoutingCall.respondSessionExpired(config: SessionConfig) {
    respond(
        HttpStatusCode.Unauthorized,
        ApiError(
            error = "SESSION_EXPIRED",
            message = "Session exceeded the maximum lifetime of ${config.maxSessionSeconds} seconds since the " +
                "original authentication. Re-authenticate via the identity provider.",
        ),
    )
}

/**
 * How long a refresh token issued to [principal] now is valid: [SessionConfig.refreshTokenLifetimeSeconds],
 * or what is left until the end of the session (see [sessionEnd]) when that is less.
 *
 * A token that outlived its session could never be redeemed, and would only keep the user's e-mail
 * address and name in the store.
 *
 * @param principal The signed-in user, whose `authTime` starts the session.
 * @return The time to live, which is negative when the session is over already.
 */
private fun SessionConfig.refreshTokenTtl(principal: AuthenticatedPrincipal): Duration =
    minOf(refreshTokenLifetimeSeconds.seconds, sessionEnd(principal.authTime) - Clock.System.now())

/**
 * Append the hand-off [code] to [returnTo] as a query parameter, preserving anything already
 * in the URL.
 *
 * [returnTo] has already been matched verbatim against `auth.allowedRedirectUris`, so this is
 * building on a value the operator wrote rather than one a caller supplied.
 *
 * @param returnTo An allowlisted absolute URL.
 * @param code The single-use hand-off code.
 * @return The redirect target.
 */
private fun appendHandoffCode(returnTo: String, code: String): String =
    URLBuilder(returnTo).apply { parameters.append(HANDOFF_CODE_PARAMETER, code) }.buildString()

/**
 * Query parameter the hand-off code arrives in at the single-page app.
 */
const val HANDOFF_CODE_PARAMETER: String = "code"

/**
 * How long a hand-off code stays redeemable.
 *
 * Thirty seconds. The code is minted by a redirect and redeemed by the page that redirect
 * lands on, so the window covers a browser navigation and a script's first fetch — no human is
 * in the loop and nothing here waits on one. Anything longer only widens the interval in which
 * a code sitting in a URL, browser history, or a proxy log is still worth something.
 */
private val HANDOFF_CODE_TTL: Duration = 30.seconds
