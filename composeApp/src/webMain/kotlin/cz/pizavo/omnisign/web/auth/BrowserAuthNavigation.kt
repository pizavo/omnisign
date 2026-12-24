@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.ui.platform.withBrowserStorage
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsString
import kotlinx.browser.window

/**
 * `sessionStorage` key under which the PKCE verifier waits out the identity-provider round trip.
 *
 * `sessionStorage` (not `localStorage`) because the verifier is meaningful for exactly one login
 * attempt in one tab: it is written just before the redirect and read once on return, and it must
 * not linger in another tab or across a browser restart.
 */
private const val VERIFIER_STORAGE_KEY = "omnisign_pkce_verifier"

/**
 * The hand-off code the server appended to the return URL, or `null` when this is an ordinary
 * page load rather than a return from login.
 *
 * @return The `code` query parameter, or `null` when absent or blank.
 */
fun handoffCodeFromUrl(): String? = queryParameter("code")

/**
 * The code with which the server returned a sign-in it refused, or `null` when this page load is no
 * return from one.
 *
 * Anyone can write one into a link, so it is only ever looked up among the codes the app knows (see
 * [LoginRefusal.ofCode]) and never shown.
 *
 * @return The query parameter [LoginRefusal.PARAMETER], or `null` when absent or blank.
 */
fun loginRefusalFromUrl(): String? = queryParameter(LoginRefusal.PARAMETER)

/**
 * Remove what a return from login put into the address bar, the hand-off code or the refusal, without
 * reloading, so a refresh or a shared URL carries neither.
 *
 * Uses `history.replaceState` against the origin+path, dropping the query string and the hash
 * entirely — the login flow is the only thing that puts anything there.
 */
fun clearLoginReturnFromUrl() {
    replaceUrl(originAndPath().toString())
}

/**
 * Persist [verifier] across the redirect to the identity provider and back.
 *
 * The verifier is read back, so that a storage that takes it and does not hand it out again counts as refused too.
 *
 * @param verifier The PKCE verifier to reclaim with [takeStoredVerifier] on return.
 * @return Whether the browser keeps it, or `false` when it refuses the site its storage ([withBrowserStorage]). The
 *   sign-in must not start then, since its return could not be redeemed, and the verifier must not be kept anywhere
 *   else instead: in the URL, say, it would travel along with the very code it protects.
 */
fun storeVerifier(verifier: String): Boolean = withBrowserStorage(false) {
    window.sessionStorage.setItem(VERIFIER_STORAGE_KEY, verifier)
    window.sessionStorage.getItem(VERIFIER_STORAGE_KEY) == verifier
}

/**
 * Reclaim and remove the verifier stored by [storeVerifier].
 *
 * A verifier the browser does not remove is handed out all the same: the code it belongs to can be redeemed only
 * once, and the next login overwrites it.
 *
 * @return The stored verifier; [StoredVerifier.Missing] when none was stored (e.g. the tab was opened
 *   directly on a URL bearing a `code`, without having started the login here); or
 *   [StoredVerifier.Blocked] when the browser refuses the site its storage ([withBrowserStorage]).
 */
fun takeStoredVerifier(): StoredVerifier {
    val stored = withBrowserStorage<StoredVerifier>(StoredVerifier.Blocked) {
        val verifier = window.sessionStorage.getItem(VERIFIER_STORAGE_KEY)
        if (verifier.isNullOrBlank()) StoredVerifier.Missing else StoredVerifier.Kept(verifier)
    }
    withBrowserStorage(Unit) { window.sessionStorage.removeItem(VERIFIER_STORAGE_KEY) }
    return stored
}

/**
 * The URL the login should return the browser to: this app's origin and path, without any query
 * or hash. This is the value sent as `returnTo`, so it must exactly match one of the server's
 * `auth.allowedRedirectUris` entries.
 *
 * @return The absolute origin+path of the current document.
 */
fun returnToUrl(): String = originAndPath().toString()

/**
 * Navigate the browser to [url], leaving the app — used to hand off to the server's
 * `/auth/redirect/{provider}`, which in turn bounces to the identity provider.
 *
 * @param url Absolute URL to navigate to.
 */
fun navigateTo(url: String) {
    assignLocation(url)
}

/**
 * Percent-encode [value] for safe inclusion as a query-parameter value (`encodeURIComponent`).
 *
 * @param value The raw value (a return URL, or a base64url challenge).
 * @return The encoded value.
 */
fun encodeUriComponent(value: String): String = encodeUriComponentJs(value).toString()

/** The JavaScript call behind [encodeUriComponent]. */
private fun encodeUriComponentJs(value: String): JsString = js("encodeURIComponent(value)")

/** The value of the query parameter [name] of the page's address, or `null` when absent or blank. */
private fun queryParameter(name: String): String? = readQueryParameter(name).toString().takeIf { it.isNotBlank() }

/** The value of the query parameter [name] of the page's address, or an empty string when absent. */
private fun readQueryParameter(name: String): JsString =
    js("(new URLSearchParams(window.location.search).get(name) || '')")

/** The origin and path of the page's address, without its query and hash. */
private fun originAndPath(): JsString =
    js("(window.location.origin + window.location.pathname)")

/** Put [url] into the address bar and the current history entry without loading it. */
private fun replaceUrl(url: String): Unit = js("window.history.replaceState(null, '', url)")

/** Load [url] in this tab, in place of the app, which stays in the tab's history. */
private fun assignLocation(url: String): Unit = js("window.location.assign(url)")
