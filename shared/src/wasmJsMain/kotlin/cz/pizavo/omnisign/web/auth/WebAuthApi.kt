package cz.pizavo.omnisign.web.auth

import arrow.core.Either
import arrow.core.flatMap
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.api.model.requests.ExchangeCodeRequest
import cz.pizavo.omnisign.api.model.requests.RefreshTokenRequest
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.SessionResponse
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.fetchOptions
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The `/auth` endpoints the web client drives directly, outside the repository layer.
 *
 * Deliberately backed by a **bare** [HttpClient] — one with no bearer-token injection and with
 * `expectSuccess` off. Two reasons. First, none of these calls should carry an access token: the
 * whole point of [refresh] and [exchange] is to *obtain* one, and a 401 from them means "no
 * session", not "token expired", so routing them through the reactive-refresh interceptor on the
 * API client would recurse. Second, a non-2xx here is an expected outcome to read — a boot-time
 * [refresh] with no cookie legitimately answers `400` — rather than an exception to catch, so the
 * client is configured to hand back the response instead of throwing.
 *
 * Every successful call writes the fresh token pair, and the user it belongs to, into
 * [authState]; [logout] clears it once the server has confirmed the sign-out.
 *
 * The refresh cookie the server sets reaches a server on another origin only through requests
 * that carry the browser's cookies, and a browser hands back the answer to such a request only
 * from a server whose CORS settings allow it. So [exchange], [refresh] and [logout] send the
 * cookies only while [sendCookies] says the server allows them.
 *
 * @param client A bare Ktor client anchored at the server base URL with JSON negotiation, no
 *   `Authorization` default, and `expectSuccess = false`.
 * @param authState The in-memory token holder this API keeps current.
 * @param requestTimeout How long [loginOptions], [refresh] and [logout] wait for each answer before
 *   giving up.
 */
class WebAuthApi(
    private val client: HttpClient,
    private val authState: WebAuthState,
    private val requestTimeout: Duration = DEFAULT_REQUEST_TIMEOUT,
) {

    /**
     * Whether [exchange], [refresh] and [logout] send the browser's cookies and take the ones the
     * server sets, which the boot turns on when the server's capabilities report that its CORS
     * settings allow them (`CapabilitiesResponse.corsAllowsCredentials`). Off, as it starts, the
     * browser sends cookies only to a server on the app's own origin, as `fetch` does by default.
     */
    var sendCookies: Boolean = false

    /**
     * The refresh token the server last refused, so that a refresh still holding it asks the
     * cookie straight away instead of spending a request on an answer already known.
     */
    private var refusedToken: String? = null

    /**
     * Held by a refresh or a sign-out while it talks to the server, so that the two never run at
     * the same time.
     */
    private val sessionLock = Mutex()

    /**
     * List the identity providers the server offers for login.
     *
     * @return The providers from `GET /auth/login`, none when the server answers that authentication
     *   is not configured, which only its operator can change; or a [ConfigurationError.LoadFailed]
     *   when the server cannot be reached, answers too late, refuses the request, as its rate limiter
     *   does, or answers with something else, all of which may pass.
     */
    suspend fun loginOptions(): OperationResult<List<LoginOptionsResponse.ProviderInfo>> =
        Either.catch { withTimeoutOrNull(requestTimeout) { readLoginOptions(client.get("auth/login")) } }
            .mapLeft { exception -> loginOptionsFailed(exception) }
            .flatMap { providers -> providers?.right() ?: loginOptionsFailed().left() }

    /**
     * Read the providers `GET /auth/login` answered with.
     *
     * @return The providers, none for a server without authentication, or `null` for any other
     *   refusal.
     */
    private suspend fun readLoginOptions(response: HttpResponse): List<LoginOptionsResponse.ProviderInfo>? =
        when (response.status) {
            HttpStatusCode.OK -> response.body<LoginOptionsResponse>().providers
            HttpStatusCode.ServiceUnavailable ->
                emptyList<LoginOptionsResponse.ProviderInfo>()
                    .takeIf { response.body<ApiError>().error == AUTH_NOT_CONFIGURED }

            else -> null
        }

    /**
     * The error for a list of providers that could not be read.
     *
     * @param cause What the request failed with, or `null` when the server refused it or did not
     *   answer in time.
     */
    private fun loginOptionsFailed(cause: Throwable? = null): ConfigurationError.LoadFailed =
        ConfigurationError.loadFromServerFailed(
            details = "The server's sign-in methods could not be read",
            cause = cause,
        )

    /**
     * Mint a session from a hand-off [code] and its [verifier] (the return leg of a login).
     *
     * @param code The hand-off code the server appended to the return URL.
     * @param verifier The PKCE verifier stashed before the redirect.
     * @return `true` and [authState] populated when `POST /auth/exchange` succeeds; `false`
     *   otherwise (unknown/expired/mismatched code — the app should restart the login).
     */
    suspend fun exchange(code: String, verifier: String): Boolean {
        val response = runCatching {
            client.post("auth/exchange") {
                withCookies()
                contentType(ContentType.Application.Json)
                setBody(ExchangeCodeRequest(code = code, codeVerifier = verifier))
            }
        }.getOrNull() ?: return false
        val tokens = readTokens(response) ?: return false
        store(tokens)
        return true
    }

    /**
     * Try to (re)establish a session against `POST /auth/refresh`.
     *
     * Sends the in-memory refresh token in the body when one is held — the mid-session case, which
     * also works cross-site where the cookie is not sent — and otherwise sends no body, letting the
     * server read the HttpOnly refresh cookie. That empty-body form is the boot-time reload-recovery
     * path: an app that just loaded has no in-memory token but may still have a valid cookie.
     *
     * When the server refuses the held token, the refresh is tried once more without a body. Every
     * tab of the app keeps its own copy of the token in memory but shares the one cookie, so
     * opening or reloading the app in another tab spends the token this tab holds when this tab
     * refreshed last, and leaves its successor in the cookie. The second try picks that successor
     * up, but only when the session it resumes belongs to the user this tab was signed in as: a
     * tab never carries on as whoever has signed in elsewhere since, and reports its session over
     * instead. That other session's token is spent all the same, because the server rotates a
     * token before it names the user; the cookie then holds its successor, which that user's tab
     * picks up through its own second try. A token the server has refused is not offered again: a
     * later refresh still holding it asks the cookie straight away. Two tabs refreshing within one
     * round trip of each other can still race for the cookie. The one that loses is signed out,
     * and when its answer arrives last it also clears the cookie, so a reload starts at the login
     * screen until the winner refreshes again.
     *
     * The refresh runs to the end even when the calling coroutine is cancelled: once the server
     * has rotated the token, dropping its answer would leave this tab holding a spent one. Each
     * request gives up after `requestTimeout` instead, because a refresh that cannot be cancelled
     * holds back every other refresh, and any sign-out, while it runs.
     *
     * A refresh and a sign-out never talk to the server at the same time: whichever comes second
     * waits for the first to finish, and a refresh that waited goes by what the tab holds when its
     * turn comes. When a sign-out has cleared the tokens it started from, it ends the session
     * without a request, rather than resume from the cookie whatever session another tab may have
     * started since; when the tab holds other tokens by then, such as those another refresh
     * obtained, it counts as refreshed.
     *
     * @return [RefreshOutcome.Refreshed] with [authState] repopulated on success;
     *   [RefreshOutcome.SessionOver] when the server answers `401` (unknown / expired / rotated-away
     *   token, or the session cap is exceeded) and the cookie holds no session of the same user, when
     *   a refresh without a body finds no cookie (`400`), or when the tab was signed out while the
     *   refresh waited; [RefreshOutcome.TransientError] when the server is unreachable, answers too
     *   late or answers otherwise — the session may still be valid, so the caller should surface a
     *   retryable error rather than sign the user out.
     */
    suspend fun refresh(): RefreshOutcome = withContext(NonCancellable) {
        val heldToken = authState.refreshToken
        val heldUser = authState.user
        sessionLock.withLock {
            when (authState.refreshToken) {
                heldToken -> refreshFrom(heldToken, heldUser)
                null -> RefreshOutcome.SessionOver
                else -> RefreshOutcome.Refreshed
            }
        }
    }

    /**
     * Revoke the session server-side and, once the server has confirmed it, clear the local tokens.
     *
     * Sends the refresh token in the body because the cookie is not scoped to `/auth/logout`. Only
     * the server's `204` confirms the sign-out: by then it has deleted the refresh token and cleared
     * the refresh cookie. Any other answer, such as a `429` from its rate limiter, or none at all may
     * leave both alive, and the cookie would then resume the session the next time the app is opened
     * in this browser. The tab therefore keeps its tokens until the server has confirmed: a sign-out
     * that fails leaves it signed in, as it still is on the server, and free to try again.
     *
     * A sign-out that starts while a refresh is under way waits for it (see [refresh]), and then
     * revokes the session the refresh left this tab holding. Like a refresh, it runs to the end even
     * when the calling coroutine is cancelled, and gives up after `requestTimeout`.
     *
     * @return `true` when the server confirmed the sign-out and the tokens are cleared; `false` when
     *   it did not, and the tab is still signed in.
     */
    suspend fun logout(): Boolean = withContext(NonCancellable) {
        sessionLock.withLock {
            val confirmed = postToken("auth/logout", authState.refreshToken)?.status == HttpStatusCode.NoContent
            if (confirmed) authState.clear()
            confirmed
        }
    }

    /**
     * Refresh the session this tab holds, as [refresh] describes, while holding [sessionLock].
     *
     * @param heldToken The refresh token this tab holds, or `null` to resume the cookie's session.
     * @param heldUser The user [heldToken] belongs to, the only one whose session the cookie may
     *   resume when the server refuses [heldToken].
     */
    private suspend fun refreshFrom(heldToken: String?, heldUser: SessionResponse?): RefreshOutcome {
        val outcome = if (heldToken != null && heldToken == refusedToken) {
            RefreshOutcome.SessionOver
        } else {
            refreshOnce(heldToken) { true }
        }
        if (heldToken == null || outcome != RefreshOutcome.SessionOver) return outcome
        refusedToken = heldToken
        return refreshOnce(token = null) { user -> heldUser != null && user.isSameUserAs(heldUser) }
    }

    /**
     * Post one refresh and store the pair it returns when [accept] takes the user it names.
     *
     * @param token The refresh token to send in the body, or `null` to send none, so the server
     *   reads the cookie.
     * @param accept Whether the session the server hands back may replace the one this tab holds.
     * @return What this attempt alone says about the session; a `400` counts as the end of it only
     *   without a body, since only then does it mean the server found no cookie either.
     */
    private suspend fun refreshOnce(token: String?, accept: (SessionResponse) -> Boolean): RefreshOutcome {
        val response = postToken("auth/refresh", token) ?: return RefreshOutcome.TransientError
        return when (response.status) {
            HttpStatusCode.OK -> {
                val tokens = readTokens(response) ?: return RefreshOutcome.TransientError
                if (accept(tokens.user)) {
                    store(tokens)
                    RefreshOutcome.Refreshed
                } else {
                    RefreshOutcome.SessionOver
                }
            }

            HttpStatusCode.Unauthorized -> RefreshOutcome.SessionOver
            HttpStatusCode.BadRequest ->
                if (token == null) RefreshOutcome.SessionOver else RefreshOutcome.TransientError

            else -> RefreshOutcome.TransientError
        }
    }

    /**
     * Post to [path] with [token] in the body, or with no body when it is `null`, giving up once
     * `requestTimeout` has passed.
     *
     * @return The response, or `null` when the server could not be reached or did not answer in time.
     */
    private suspend fun postToken(path: String, token: String?): HttpResponse? =
        try {
            withTimeoutOrNull(requestTimeout) {
                client.post(path) {
                    withCookies()
                    token?.let {
                        contentType(ContentType.Application.Json)
                        setBody(RefreshTokenRequest(it))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    /**
     * Have the browser send its cookies with this request, and keep the ones the answer sets,
     * when [sendCookies] is on; otherwise leave `fetch` at its default, which does so only on the
     * app's own origin.
     */
    private fun HttpRequestBuilder.withCookies() {
        if (sendCookies) fetchOptions { credentials = "include".toJsString() }
    }

    /**
     * Read the [TokenResponse] of a `200` [response].
     *
     * @return The token pair and its user, or `null` for any other status or an unreadable body.
     */
    private suspend fun readTokens(response: HttpResponse): TokenResponse? {
        if (response.status != HttpStatusCode.OK) return null
        return try {
            response.body<TokenResponse>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Make [tokens] the session this tab holds.
     */
    private fun store(tokens: TokenResponse) {
        authState.set(accessToken = tokens.token, refreshToken = tokens.refreshToken, user = tokens.user)
    }

    /**
     * Whether this user and [other] are the same person at the same identity provider.
     */
    private fun SessionResponse.isSameUserAs(other: SessionResponse): Boolean =
        userId == other.userId && providerName == other.providerName

    companion object {
        /** The error code with which the server says that it has no authentication configured. */
        private const val AUTH_NOT_CONFIGURED = "AUTH_NOT_CONFIGURED"

        /**
         * How long [loginOptions], [refresh] and [logout] wait for each answer by default. Generous,
         * since an answer normally takes one round trip; it only bounds a server that has stopped
         * answering.
         */
        val DEFAULT_REQUEST_TIMEOUT: Duration = 30.seconds
    }
}
