package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.LoginRefusal

/**
 * Decide, at boot, whether the app can render or the user must sign in.
 *
 * Runs only when the server reports `authEnabled`. Four paths, in order:
 *
 * 1. **Return from login.** The URL carries a hand-off `code`. The code is cleared from the
 *    address bar immediately (so a reload or shared link cannot replay it), the stashed PKCE
 *    verifier is reclaimed, and the two are exchanged for a session. A missing verifier or a
 *    rejected exchange falls through rather than dead-ending.
 * 2. **Return from a refused login.** The URL carries the server's refusal instead of a code. It is
 *    cleared from the address bar and the login's verifier is dropped, since no code will come for it.
 * 3. **Resume.** With no code — or after a refusal or a failed exchange — a bodyless `/auth/refresh`
 *    tries the HttpOnly refresh cookie, which survives a reload when the server is on the app's own
 *    origin, or on another origin of the same site whose CORS settings allow credentials (see
 *    [signInApi]). Success means the returning user never sees the login screen.
 * 4. **Sign in.** Nothing resumed, so the login screen is shown; when this load *had* a refusal or a
 *    code that failed, that is flagged so the screen can explain rather than present a blank prompt.
 *
 * @param authApi The auth API used to exchange the code and to refresh.
 * @return The outcome the caller renders from.
 */
suspend fun establishSession(authApi: WebAuthApi): SessionOutcome {
    val code = handoffCodeFromUrl()
    val refusalCode = loginRefusalFromUrl()
    val returned = code != null || refusalCode != null
    if (returned) {
        clearLoginReturnFromUrl()
        val verifier = takeStoredVerifier()
        if (code != null && verifier != null && authApi.exchange(code, verifier)) {
            return SessionOutcome(authenticated = true)
        }
    }

    if (authApi.refresh() == RefreshOutcome.Refreshed) {
        return SessionOutcome(authenticated = true)
    }
    return SessionOutcome(
        authenticated = false,
        loginFailed = returned,
        refusal = if (code == null) LoginRefusal.ofCode(refusalCode) else null,
    )
}

/**
 * Begin an interactive login with [provider]: generate a PKCE hand-off, stash the verifier, and
 * navigate to the server's `/auth/redirect/{provider}` carrying the return URL and challenge.
 *
 * This leaves the app — `navigateTo` is a full browser navigation — so nothing after it runs; the
 * flow resumes when the server sends the browser back to [returnToUrl] with a `code` or a refusal,
 * at which point [establishSession] takes over on the fresh page load.
 *
 * @param serverBaseUrl Base URL of the server, or empty for a same-origin deployment.
 * @param provider The chosen provider; its `loginUrl` is the `/auth/redirect/{name}` path.
 */
suspend fun startLogin(serverBaseUrl: String, provider: LoginOptionsResponse.ProviderInfo) {
    val handoff = generatePkceHandoff()
    storeVerifier(handoff.verifier)
    val base = serverBaseUrl.trimEnd('/')
    val target = base + provider.loginUrl +
        "?returnTo=" + encodeUriComponent(returnToUrl()) +
        "&handoffChallenge=" + encodeUriComponent(handoff.challenge)
    navigateTo(target)
}
