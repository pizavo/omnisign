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
 *    verifier is reclaimed, and the two are exchanged for a session. A missing verifier, one the
 *    browser does not let the app read, or a rejected exchange falls through rather than dead-ending.
 * 2. **Return from a refused login.** The URL carries the server's refusal instead of a code. It is
 *    cleared from the address bar and the login's verifier is dropped, since no code will come for it.
 * 3. **Resume.** With no code — or after a refusal or a failed exchange — a bodyless `/auth/refresh`
 *    tries the HttpOnly refresh cookie, which survives a reload when the server is on the app's own
 *    origin, or on another origin of the same site whose CORS settings allow credentials (see
 *    [signInApi]). Success means the returning user never sees the login screen.
 * 4. **Sign in.** Nothing resumed, so the login screen is shown; when this load *had* a refusal or a
 *    code that failed, that is flagged so the screen can explain rather than present a blank prompt,
 *    and so is a browser that keeps the code's verifier from the app, which only its user can change.
 *
 * @param authApi The auth API used to exchange the code and to refresh.
 * @return The outcome the caller renders from.
 */
suspend fun establishSession(authApi: WebAuthApi): SessionOutcome {
    val code = handoffCodeFromUrl()
    val refusalCode = loginRefusalFromUrl()
    val returned = code != null || refusalCode != null
    var siteDataBlocked = false
    if (returned) {
        clearLoginReturnFromUrl()
        val stored = takeStoredVerifier()
        if (code != null && stored is StoredVerifier.Kept && authApi.exchange(code, stored.value)) {
            return SessionOutcome(authenticated = true)
        }
        siteDataBlocked = code != null && stored == StoredVerifier.Blocked
    }

    if (authApi.refresh() == RefreshOutcome.Refreshed) {
        return SessionOutcome(authenticated = true)
    }
    return SessionOutcome(
        authenticated = false,
        loginFailed = returned,
        refusal = if (code == null) LoginRefusal.ofCode(refusalCode) else null,
        siteDataBlocked = siteDataBlocked,
    )
}

/**
 * Begin an interactive login with [provider]: generate a PKCE hand-off, stash the verifier, and
 * navigate to the server's `/auth/redirect/{provider}` carrying the return URL and challenge.
 *
 * This leaves the app — [navigateTo] is a full browser navigation — and the flow resumes when the
 * server sends the browser back to [returnToUrl] with a `code` or a refusal, at which point
 * [establishSession] takes over on the fresh page load.
 *
 * A browser that does not keep the verifier, as one set to block the data of sites, stays where it
 * is: the sign-in could not be completed on its return.
 *
 * @param serverBaseUrl Base URL of the server, or empty for a same-origin deployment.
 * @param provider The chosen provider; its `loginUrl` is the `/auth/redirect/{name}` path.
 * @param navigate Leaves the app for the URL it is given.
 * @return Whether the login was started, or `false` when the browser does not keep the verifier.
 */
suspend fun startLogin(
    serverBaseUrl: String,
    provider: LoginOptionsResponse.ProviderInfo,
    navigate: (String) -> Unit = ::navigateTo,
): Boolean {
    val handoff = generatePkceHandoff()
    if (!storeVerifier(handoff.verifier)) return false
    val base = serverBaseUrl.trimEnd('/')
    val target = base + provider.loginUrl +
        "?returnTo=" + encodeUriComponent(returnToUrl()) +
        "&handoffChallenge=" + encodeUriComponent(handoff.challenge)
    navigate(target)
    return true
}
