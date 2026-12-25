package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.auth.JwtSessionService
import cz.pizavo.omnisign.auth.LOGIN_FLOW_TTL
import cz.pizavo.omnisign.auth.LoginRequest
import cz.pizavo.omnisign.auth.LoginRequestStore
import cz.pizavo.omnisign.auth.OUTBOUND_PROXY_FAILURE_MESSAGE
import cz.pizavo.omnisign.auth.OidcDiscoveryService
import cz.pizavo.omnisign.auth.PkceChallenge
import cz.pizavo.omnisign.auth.PkceService
import cz.pizavo.omnisign.auth.acceptLoginState
import cz.pizavo.omnisign.auth.clearLoginFlowCookie
import cz.pizavo.omnisign.auth.failedCodeExchangeWarning
import cz.pizavo.omnisign.auth.hasAcceptedLoginState
import cz.pizavo.omnisign.auth.hasLoginFlowCookie
import cz.pizavo.omnisign.auth.outboundProxyFailure
import cz.pizavo.omnisign.auth.outboundProxyFailureWarning
import cz.pizavo.omnisign.auth.requireAssumableEmailVerification
import cz.pizavo.omnisign.auth.returnRefusedLogin
import cz.pizavo.omnisign.auth.setLoginFlowCookie
import cz.pizavo.omnisign.auth.takeLoginRequest
import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.domain.model.text.shownUrl
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import io.ktor.util.NonceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.koin.ktor.ext.get
import org.koin.ktor.ext.inject

private val logger = KotlinLogging.logger {}

/**
 * Install and configure the Ktor [Authentication] plugin.
 *
 * This function is called unconditionally during server bootstrap so that
 * `authenticate {}` blocks in routes (e.g. `/auth/session`) always have a registered
 * provider to reference, even when authentication is disabled.
 *
 * Two authentication provider families are registered:
 *
 * 1. **`jwt-api`** ([JwtSessionService.AUTH_NAME_JWT]) — validates HMAC-signed JWT
 *    (HS256/HS384/HS512) Bearer tokens. While authentication is off, with [config] `null`
 *    or setting `enabled: false`, the provider is registered but always challenges with
 *    `401` (no valid token can ever be produced without the secret, which the server reads
 *    only for an enabled block), effectively disabling authentication while keeping the
 *    plugin installed. The [JwtSessionService] is taken from Koin here, at startup, rather
 *    than on the first Bearer request, so that a secret shorter than 64 bytes or an algorithm
 *    the service does not implement stops the server before it serves a request (see
 *    [serverModule][cz.pizavo.omnisign.di.serverModule]). While authentication is off there
 *    is no secret, and the service has nothing to check.
 *
 * 2. **`oidc-{name}`** — one [OAuthServerSettings.OAuth2ServerSettings] block per
 *    [OidcProviderConfig] in [config], registered only while it sets `enabled: true`, so the
 *    providers of a disabled block are never contacted and need none of their secrets. Each
 *    provider's authorization and token endpoints are resolved from the OIDC discovery
 *    document (or hard-coded for GitHub). These
 *    providers back **both** legs of the authorization-code flow: `/auth/redirect/{name}`
 *    (where the provider issues the `302` challenge to the IdP) and `/auth/callback/{name}`
 *    (where it exchanges the returned `code` for tokens and produces the
 *    [OAuthAccessTokenResponse.OAuth2] principal). Both routes must therefore live inside
 *    the same `authenticate("oidc-{name}") { }` block — Ktor only runs the OAuth
 *    interceptor for routes enclosed by it, so a callback mounted outside would never
 *    perform the token exchange and would always see a `null` principal.
 *
 *    The token-exchange POST uses the shared [HttpClient] from
 *    [serverModule][cz.pizavo.omnisign.di.serverModule] — the same client the discovery,
 *    UserInfo, and id_token-verification services use. Injecting it (rather than
 *    constructing one here) keeps a single configured outbound client for all IdP traffic
 *    and lets tests substitute a `MockEngine` for the IdP.
 *
 *    Each `oauth { … }` block is configured with the injected [NonceManager], a
 *    [StatelessHmacNonceManager][io.ktor.util.StatelessHmacNonceManager] keyed with
 *    `auth.oauthStateSecret` (see [serverModule][cz.pizavo.omnisign.di.serverModule]), so the
 *    callback accepts only a `state` this server issued within [LOGIN_FLOW_TTL]. Ktor's
 *    default `nonceManager`, `GenerateOnlyNonceManager`, accepts any `state` at all.
 *
 *    That alone does not stop login CSRF: anyone can start a login, sign in as themselves,
 *    stop before the callback and lead another person's browser to it, where the `state` is
 *    just as valid. The callback therefore also requires the cookie the redirect leg sets for
 *    its `state` (see [setLoginFlowCookie]), which only the browser that started the login
 *    holds.
 *
 *    Each `oauth { … }` block also performs PKCE (RFC 7636) via [PkceService] when
 *    [OidcProviderConfig.pkce] is `true` (the default), binding the authorization code to
 *    the login that requested it ([PkceService] explains why a confidential client needs
 *    that). Four of Ktor's hooks share the work, keyed by the OAuth `state`:
 *    - `onStateCreated` runs on the redirect leg as soon as Ktor has generated the `state`.
 *      It stores a fresh verifier, keeps the matching challenge in the call's attributes, parks
 *      any [LoginRequest] the caller asked for into [LoginRequestStore], and then sets the login
 *      cookie, so that a login the database cannot store leaves none. It suspends, so these
 *      database writes do not hold a call thread.
 *    - `authorizeUrlInterceptor` appends that challenge to the authorize URL as
 *      `code_challenge` + `code_challenge_method=S256`.
 *    - `verifyState` runs first on the callback leg. It hands the `state` to the nonce
 *      manager, then requires the login cookie and clears it (see `acceptsLoginState`).
 *      When it refuses, the callback is answered `401` without exchanging the code, and the log
 *      says why.
 *    - `extraTokenParametersProvider` runs on the callback leg only after `verifyState` has
 *      accepted the `state`, and takes the verifier for the token-exchange POST. A forged or
 *      expired `state`, or one the browser holds no cookie for, therefore spends no verifier.
 *      A valid `state` with no verifier left (one used already, which the stateless nonce
 *      manager cannot tell, or one issued before a reboot, see
 *      [serverModule][cz.pizavo.omnisign.di.serverModule]) is refused rather than exchanged
 *      without one, since an identity provider accepts a code requested without a challenge
 *      when no verifier comes with it. The hook can only refuse by throwing; the callback is
 *      answered `401`, as it is for an expired `state`.
 *
 *    The `state`, the login cookie, the verifier and the parked request all live for
 *    [LOGIN_FLOW_TTL].
 *
 *    A login that fails before the callback's handler runs, because the user cancels it at the
 *    identity provider, a hook above refuses it or the code exchange fails, ends in Ktor's
 *    `fallback`. There `answerFailedLogin` sends a browser that started the login with a hand-off
 *    back to its app, under the checks a hand-off is under, and answers any other caller `401` with
 *    the reason. It answers every failure, since Ktor would start a new login for a code the
 *    identity provider refuses (`invalid_grant`), over and over where it refuses each one. A cancelled login
 *    is over like a completed one: its cookie is cleared and, with PKCE, its verifier is taken, so
 *    that its `state` completes no login afterwards, even for a client that kept the cookie.
 *
 *    A provider whose preset returns with `response_mode=form_post`
 *    ([SsoProviderPreset.formPostCallback], as Apple's) is asked for it on the authorize URL.
 *    Its `POST` reaches the callback as a `GET` through [configureFormPostCallbacks], so these
 *    hooks run for it unchanged.
 *
 * @param config Root authentication configuration, or `null` when the server configuration has
 *   none.
 * @param externalUrl Base public URL of the server used to build OAuth2 redirect URIs.
 *   Ignored while authentication is off.
 * @param secureCookies Whether the login cookies carry `Secure` and the `__Host-` prefix; `true`
 *   whenever the deployment terminates TLS itself or sits behind a proxy that does.
 */
fun Application.configureAuthentication(config: AuthConfig?, externalUrl: String = "", secureCookies: Boolean = false) {
    val jwtService = get<JwtSessionService>()
    val discoveryService by inject<OidcDiscoveryService>()
    val oauthNonceManager by inject<NonceManager>()
    val pkceService by inject<PkceService>()
    val serverSecrets by inject<ServerSecrets>()
    val httpClient by inject<HttpClient>()
    val loginRequestStore by inject<LoginRequestStore>()

    install(Authentication) {
        bearer(JwtSessionService.AUTH_NAME_JWT) {
            authenticate { tokenCredential ->
                jwtService.verify(tokenCredential.token)
            }
        }

        config?.takeIf { it.enabled }?.providers?.filterIsInstance<OidcProviderConfig>()?.forEach { provider ->
            val authName = "${JwtSessionService.AUTH_NAME_OIDC_PREFIX}${provider.name}"
            val redirectUrl = "$externalUrl/auth/callback/${provider.name}"

            val (authUrl, tokenUrl) = resolveEndpoints(provider, discoveryService)
            val clientSecret = checkNotNull(serverSecrets.oidcClientSecrets[provider.name]) {
                "OIDC client secret for provider '${provider.name}' was not resolved at startup — " +
                    "this is a programming error in ServerSecrets.resolveFromEnv (every configured " +
                    "OIDC provider should have its env var resolved)."
            }

            oauth(authName) {
                urlProvider = { redirectUrl }
                settings = OAuthServerSettings.OAuth2ServerSettings(
                    name = provider.name,
                    authorizeUrl = authUrl,
                    accessTokenUrl = tokenUrl,
                    clientId = provider.clientId,
                    clientSecret = clientSecret.value,
                    requestMethod = io.ktor.http.HttpMethod.Post,
                    defaultScopes = provider.scopes,
                    extraAuthParameters = if (provider.preset?.formPostCallback == true) {
                        listOf("response_mode" to "form_post")
                    } else {
                        emptyList()
                    },
                    nonceManager = oauthNonceManager,
                    onStateCreated = { call, state ->
                        if (provider.pkce) call.attributes.put(PKCE_CHALLENGE, pkceService.begin(state))
                        call.requestedLoginHandoff()?.let { loginRequestStore.put(state, it, LOGIN_FLOW_TTL) }
                        call.response.setLoginFlowCookie(state, secureCookies)
                    },
                    verifyState = { call, state ->
                        call.acceptsLoginState(state, oauthNonceManager, provider.name, secureCookies)
                    },
                    authorizeUrlInterceptor = { request ->
                        request.call.attributes.getOrNull(PKCE_CHALLENGE)?.let { challenge ->
                            parameters.append("code_challenge", challenge.challenge)
                            parameters.append("code_challenge_method", challenge.method)
                        }
                    },
                    extraTokenParametersProvider = { call, callback ->
                        val parameters = if (provider.pkce) {
                            val verifier = pkceService.takeVerifier(callback.state, provider.name) ?: run {
                                logger.warn {
                                    "Refused a login callback for provider '${provider.name}': its state is " +
                                        "valid but has no PKCE verifier left, so it was used already, or issued " +
                                        "before a reboot or by another server. The code was not exchanged."
                                }
                                error("No PKCE verifier is left for this state")
                            }
                            listOf("code_verifier" to verifier)
                        } else {
                            emptyList()
                        }
                        call.attributes.put(CODE_SENT, Unit)
                        parameters
                    },
                )
                client = httpClient
                fallback = { failure ->
                    if (failure is OAuth2RedirectError) {
                        val state = request.queryParameters["state"]
                        if (acceptsLoginState(state, oauthNonceManager, provider.name, secureCookies)) {
                            state?.let { pkceService.consume(it) }
                        }
                    }
                    answerFailedLogin(failure, provider.name, loginRequestStore, config.allowedRedirectUris)
                }
            }

            val pkceLabel = if (provider.pkce) " — PKCE enabled" else " — PKCE disabled"
            logger.info {
                "Registered OIDC provider '${provider.name}' (${provider.displayName}) — redirect: " +
                    "${shownUrl(redirectUrl)}$pkceLabel"
            }
        }
    }
}

/**
 * Check that the login with [state] is one this server issued within the login flow's lifetime and this browser
 * started, spending its cookie, and note it as accepted (see [acceptLoginState]). When it is not, the log says why, and
 * nothing of what the callback's query says, since anyone can write such a query.
 *
 * @param state The `state` the callback returned, or `null` when it returned none, which [loginCallbackFilter] has
 *   refused before.
 * @param nonceManager Checks that this server issued the `state`.
 * @param providerName The provider's configured name, for the log.
 * @param secure Whether the cookie was set with `Secure` and so named with the `__Host-` prefix.
 * @return `true` when both hold.
 */
private suspend fun ApplicationCall.acceptsLoginState(
    state: String?,
    nonceManager: NonceManager,
    providerName: String,
    secure: Boolean,
): Boolean {
    if (state == null) return false
    if (!nonceManager.verifyNonce(state)) {
        logger.info {
            "Refused a login callback for provider '$providerName': its state is older than $LOGIN_FLOW_TTL or " +
                "was not issued with this server's auth.oauthStateSecret"
        }
        return false
    }
    if (!spendLoginFlowCookie(state, providerName, secure)) return false
    acceptLoginState(state)
    return true
}

/**
 * Take the PKCE verifier of the login with [state] (see [PkceService.consume]) and log an exception that keeps the
 * server from it. Ktor turns the exception into a failed login and would mention it at its own trace level alone.
 *
 * @param providerName The provider's configured name, for the log.
 * @return The verifier, or `null` when the login has none left.
 */
private suspend fun PkceService.takeVerifier(state: String, providerName: String): String? = try {
    consume(state)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    logger.error(e) { "Could not look up the PKCE verifier of a login through provider '$providerName'" }
    throw e
}

/**
 * Answer a login that failed before the callback's handler ran: send its browser back to the app that started it,
 * saying whether the login was cancelled, failed, or failed at the server's outbound proxy, where the provider had no
 * part in it (see [returnRefusedLogin]), or answer `401` with the reason when
 * the login was started without a hand-off, names a page `auth.allowedRedirectUris` lacks, or has not been accepted
 * by [acceptsLoginState].
 *
 * What the callback's query says beside the error's code is passed on neither to the app, nor in the answer, nor to
 * the message logged here, since anyone can write such a query. A code the provider did not redeem is logged as a
 * warning that names the settings to check (see [failedCodeExchangeWarning]), and one that never got through the proxy
 * as one that names the proxy (see [outboundProxyFailureWarning]). The answer names no setting and no proxy, since a
 * caller has no business with them, and says to ask the operator when a new sign-in fails too.
 *
 * @param failure What failed.
 * @param providerName The provider's configured name, for the log and the answer.
 * @param loginRequestStore Holds what the app asked for when it started the login.
 * @param allowedRedirectUris The pages a login may return to.
 */
private suspend fun ApplicationCall.answerFailedLogin(
    failure: AuthenticationFailedCause.Error,
    providerName: String,
    loginRequestStore: LoginRequestStore,
    allowedRedirectUris: List<String>,
) {
    val cancelled = failure is OAuth2RedirectError && failure.error in CANCELLED_LOGIN_ERRORS
    val codeSent = CODE_SENT in attributes
    val proxyFailure = if (codeSent) failure.outboundProxyFailure() else null
    val refusal = when {
        proxyFailure != null -> LoginRefusal.PROXY_FAILED
        cancelled && hasAcceptedLoginState() -> LoginRefusal.ACCESS_DENIED
        else -> LoginRefusal.OAUTH_FAILED
    }
    if (proxyFailure != null) {
        logger.warn { outboundProxyFailureWarning(providerName, proxyFailure) }
    } else if (codeSent) {
        logger.warn { failedCodeExchangeWarning(providerName, failure) }
    }
    if (returnRefusedLogin(takeLoginRequest(loginRequestStore), refusal, allowedRedirectUris)) {
        if (!codeSent) {
            logger.info {
                "A login through provider '$providerName' failed with ${refusal.name} before it was completed"
            }
        }
        return
    }
    if (!hasAcceptedLoginState()) {
        respondLoginOver()
        return
    }
    val message = when {
        refusal == LoginRefusal.PROXY_FAILED -> OUTBOUND_PROXY_FAILURE_MESSAGE

        refusal == LoginRefusal.ACCESS_DENIED ->
            "The sign-in was cancelled, or provider '$providerName' refused it."

        failure is OAuth2InvalidGrantError ->
            "Provider '$providerName' refused the authorization code of this sign-in, for instance because the " +
                "code had expired. Start a new sign-in."

        else ->
            "The sign-in through provider '$providerName' failed. Start a new one, and if that fails too, tell the " +
                "operator of this server."
    }
    respond(HttpStatusCode.Unauthorized, ApiError(error = refusal.name, message = message))
}

/**
 * Answer a callback that belongs to no login under way in this browser with `401`: its `state` is missing, has expired,
 * was not issued by this server or was used already, or the browser lacks the login's cookie.
 */
internal suspend fun ApplicationCall.respondLoginOver() {
    respond(
        HttpStatusCode.Unauthorized,
        ApiError(
            error = LoginRefusal.OAUTH_FAILED.name,
            message = "This sign-in is over, or it was started in another browser or with cookies blocked. " +
                "Start a new one.",
        ),
    )
}

/**
 * The `error` values with which an identity provider says that the user cancelled the login or that it refused it:
 * RFC 6749's, and the one Sign in with Apple sends instead.
 */
private val CANCELLED_LOGIN_ERRORS = setOf("access_denied", "user_cancelled_authorize")

/**
 * Spend the cookie that ties the login with [state] to this browser, as `verifyState` does once the
 * nonce manager has accepted [state]: clear the cookie when the browser holds it, and refuse the
 * login when it does not.
 *
 * A browser without the cookie is not the one that started the login: the login was started in
 * another browser or with cookies blocked, or someone is leading this browser through a login of
 * their own (see [setLoginFlowCookie]).
 *
 * @param state The `state` the callback returned, which the nonce manager has accepted.
 * @param providerName The provider's configured name, for the log.
 * @param secure Whether the cookie was set with `Secure` and so named with the `__Host-` prefix.
 * @return `true` when the browser held the cookie.
 */
private fun ApplicationCall.spendLoginFlowCookie(state: String, providerName: String, secure: Boolean): Boolean {
    if (!request.hasLoginFlowCookie(state, secure)) {
        logger.warn {
            "Refused a login callback for provider '$providerName': the browser lacks the cookie set when " +
                "the login started, so it is not the browser that started it. The login was started in " +
                "another browser or with cookies blocked, or someone tried to complete their own login in " +
                "this browser. The code was not exchanged."
        }
        return false
    }
    response.clearLoginFlowCookie(state, secure)
    return true
}

/**
 * Read the hand-off parameters a single-page app appends to `GET /auth/redirect/{provider}`.
 *
 * Both are required together. Answering `null` when only one is present is what makes the
 * omission visible: the login completes and the callback replies with token JSON instead of
 * redirecting, so a client that forgets the challenge lands on a page of JSON rather than
 * silently receiving an unbound hand-off code. There is no configuration under which half a
 * hand-off is a thing to honour. The `returnTo` is one of `auth.allowedRedirectUris`, since
 * [loginReturnFilter] has refused any other before the login starts.
 *
 * Read on the redirect leg alone, where a login starts, and once more when it cannot be started,
 * to tell the app (see [failedLoginReturn]).
 *
 * @return The requested hand-off, or `null` when this is not a hand-off login.
 */
internal fun ApplicationCall.requestedLoginHandoff(): LoginRequest? {
    val returnTo = request.queryParameters[RETURN_TO_PARAMETER]?.takeIf { it.isNotBlank() } ?: return null
    val challenge = request.queryParameters[HANDOFF_CHALLENGE_PARAMETER]?.takeIf { it.isNotBlank() } ?: return null
    if (returnTo.length > MAX_RETURN_TO_LENGTH || challenge.length > MAX_HANDOFF_CHALLENGE_LENGTH) {
        logger.warn {
            "Ignoring a login hand-off with an over-long returnTo (${returnTo.length} chars) or " +
                "handoffChallenge (${challenge.length} chars); the login will complete without a hand-off. " +
                "A valid challenge is 43 chars and returnTo is one of the configured redirect URIs, so this " +
                "is a malformed client request rather than anything to store — bounding it here keeps an " +
                "oversize value from being rejected by the login_requests column widths on a non-SQLite backend."
        }
        return null
    }
    return LoginRequest(returnTo = returnTo, handoffChallenge = challenge)
}

/**
 * Call attribute in which `onStateCreated` hands the authorize URL interceptor the challenge for
 * the verifier it has just stored.
 */
private val PKCE_CHALLENGE = AttributeKey<PkceChallenge>("OmniSignPkceChallenge")

/**
 * Call attribute that `extraTokenParametersProvider`, the last hook before the token request, sets on a callback whose
 * code goes to the provider. From then on a failure is one of the exchange, and before it one of this server's checks.
 */
private val CODE_SENT = AttributeKey<Unit>("OmniSignCodeSent")

/**
 * Query parameter naming the page a single-page app wants the finished login returned to.
 */
const val RETURN_TO_PARAMETER: String = "returnTo"

/**
 * Query parameter carrying the app's PKCE `S256` challenge for the hand-off code.
 */
const val HANDOFF_CHALLENGE_PARAMETER: String = "handoffChallenge"

/**
 * Upper bound on the `returnTo` a hand-off request may carry, matching the `login_requests`
 * `return_to` column. The value is one of the configured (short) redirect URIs, so only an entry
 * of `auth.allowedRedirectUris` longer than the column itself is dropped here.
 */
private const val MAX_RETURN_TO_LENGTH = 2048

/**
 * Upper bound on the `handoffChallenge` a hand-off request may carry, matching the
 * `login_requests` `handoff_challenge` column and RFC 7636's 128-char verifier cap. A valid
 * S256 challenge is 43 characters; anything longer cannot match a real verifier's digest.
 */
private const val MAX_HANDOFF_CHALLENGE_LENGTH = 128

/**
 * Resolve authorization and token endpoint URLs for an OIDC provider, either from the
 * discovery document or from hard-coded values for providers without a standard discovery
 * endpoint (GitHub).
 *
 * The OIDC discovery fetch is performed synchronously during application startup so that
 * any unreachable IdP surfaces as an immediate startup failure rather than a runtime error.
 * The fetched document is also where [requireAssumableEmailVerification] refuses a provider
 * that assumes its addresses verified on one of Entra ID's multi-tenant endpoints, and where a
 * provider without a UserInfo endpoint, such as Apple, is refused unless its id_token is
 * verified, since the callback then has nothing else to identify the user by.
 *
 * @throws IllegalArgumentException when [provider] assumes verification on such an endpoint,
 *   or names no UserInfo endpoint with [OidcProviderConfig.verifyIdToken] off.
 */
private fun resolveEndpoints(
    provider: OidcProviderConfig,
    discoveryService: OidcDiscoveryService,
): Pair<String, String> {
    if (provider.preset == SsoProviderPreset.GITHUB) {
        return OidcDiscoveryService.GITHUB_AUTHORIZATION_URL to OidcDiscoveryService.GITHUB_TOKEN_URL
    }

    val doc = runBlocking { discoveryService.discover(provider) }
    requireAssumableEmailVerification(provider, doc)
    require(doc.userInfoEndpoint != null || provider.verifyIdToken) {
        "provider '${provider.name}' has no UserInfo endpoint, so only its verified id_token can " +
            "say who signs in. Remove verifyIdToken: false from it."
    }
    return doc.authorizationEndpoint to doc.tokenEndpoint
}


