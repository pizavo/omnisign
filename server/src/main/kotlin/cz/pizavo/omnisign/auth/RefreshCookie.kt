package cz.pizavo.omnisign.auth

import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.renderSetCookieHeader
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.response.ApplicationResponse

/**
 * Name of the cookie carrying the refresh token for browser clients, without the `__Host-` prefix it
 * has when it is `Secure`; see [refreshCookieName].
 */
const val REFRESH_TOKEN_COOKIE: String = "omnisign_refresh"

/**
 * Path on which server 2.1.0 and older set the refresh cookie, always under the plain name
 * [REFRESH_TOKEN_COOKIE]; see [clearOutdatedRefreshCookie].
 */
private const val OUTDATED_REFRESH_COOKIE_PATH = "/auth/refresh"

/**
 * Name of the refresh cookie: [REFRESH_TOKEN_COOKIE], after the prefix `__Host-` when it is [secure].
 *
 * Without the prefix, which keeps every other host from setting the cookie (see
 * [hostOnlyCookieName]), a site on a sibling subdomain could set one for the whole parent domain with
 * a refresh token of its own login, and the web app, which resumes a session from the cookie as it
 * loads, would work in that account without its user noticing (login CSRF).
 *
 * @param secure Whether the cookie is set with `Secure`; see [setRefreshCookie].
 */
internal fun refreshCookieName(secure: Boolean): String = hostOnlyCookieName(REFRESH_TOKEN_COOKIE, secure)

/**
 * Write the refresh cookie carrying [token].
 *
 * Attributes, and why each one:
 *
 * - **`HttpOnly`** — script cannot read it. This does not make the token unreachable from a
 *   compromised page (script can still *call* `/auth/refresh` and be handed a fresh one), but it
 *   does mean the copy that outlives the page is not sitting somewhere `localStorage` would put
 *   it, where a single injection could exfiltrate it verbatim.
 * - **`Secure`** when [secure] — the token must not be readable off the wire. Conditional rather
 *   than unconditional because a `Secure` cookie is dropped wholesale over plain HTTP, which
 *   would silently disable the cookie path for local development; the flag follows the same
 *   `tls != null || proxy.enabled` signal the CORS scheme allowlist uses. The name then starts with
 *   `__Host-`, so that no other host can plant the cookie (see [refreshCookieName]).
 * - **`SameSite=Lax`** — the cookie rides along with same-site requests, including the app's
 *   `fetch` to the API on a sibling host or a second port, which the web app sends with the
 *   browser's cookies when the capabilities report that the CORS settings allow credentials,
 *   and is withheld from genuinely cross-site ones. The alternative, `SameSite=None`, is what a
 *   cross-site deployment would need — and is precisely what browsers now block by default as a
 *   third-party cookie, so it would trade a clean fallback for an unreliable one. A cross-site
 *   app instead finds no cookie: `/auth/refresh` answers `400 MISSING_REFRESH_TOKEN`, and the app
 *   shows its sign-in screen, as it does after the browser was closed.
 * - **`Path=/`** — which the `__Host-` prefix requires. The browser therefore sends the token with
 *   every request to this host, not to `/auth/refresh` alone, and also to whatever else a reverse
 *   proxy serves on it. The server reads the cookie at `/auth/refresh` only. A narrower path would
 *   rule the prefix out, and a token that travels to its own host more often than it has to is a
 *   smaller risk than a session another host can plant. The path is the same over plain HTTP.
 * - **No `Max-Age`/`Expires`** — a session cookie, gone when the browser closes. It matches what
 *   the server will honour anyway (`auth.session.maxSessionSeconds` caps a session at 8 hours by
 *   default, so a persistent cookie would mostly be promising time the server would refuse), it
 *   keeps a shared or stolen machine from resuming someone's session, and it keeps the cookie on
 *   the strictly-necessary side of the ePrivacy consent line rather than the "ask first" side.
 * - **Host-only** (no `Domain`) — sent to the exact host that set it, so a sibling subdomain
 *   cannot read it.
 *
 * The header is rendered directly with `includeEncoding = false` rather than through
 * `response.cookies.append`, which would otherwise tack a `$x-enc=<encoding>` marker attribute onto
 * every `Set-Cookie` (Ktor records the encoding there so its own parser can round-trip non-URI
 * encodings). Browsers ignore that unknown attribute and the cookie works either way, but it is
 * non-standard noise on a browser-facing session cookie, so it is left off. The token is base64url
 * (`A–Z a–z 0–9 - _`), all URI-unreserved, so the default URI encoding is a no-op on the value and
 * [refreshCookie] reads it back unchanged.
 *
 * @param token The plaintext refresh token to hand to the browser.
 * @param secure Whether to set the `Secure` attribute and the `__Host-` prefix — `true` whenever the
 *   deployment terminates TLS itself or sits behind a proxy that does.
 */
fun ApplicationResponse.setRefreshCookie(token: String, secure: Boolean) {
    headers.append(
        HttpHeaders.SetCookie,
        renderSetCookieHeader(
            name = refreshCookieName(secure),
            value = token,
            encoding = CookieEncoding.URI_ENCODING,
            path = HOST_ONLY_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
            includeEncoding = false,
        ),
    )
}

/**
 * Clear the refresh cookie.
 *
 * Name, path and `Secure` must match the values the cookie was set with or the browser treats it as a
 * different cookie and leaves the original in place.
 *
 * @param secure The same value passed to [setRefreshCookie].
 */
fun ApplicationResponse.clearRefreshCookie(secure: Boolean) {
    expireRefreshCookie(refreshCookieName(secure), HOST_ONLY_COOKIE_PATH, secure)
}

/**
 * Clear the refresh cookie of server 2.1.0 or older when this request carries it and the server is
 * reached over a secure connection, so that no token the server will never read stays in the browser.
 *
 * That cookie had the plain name [REFRESH_TOKEN_COOKIE], which any host under the same parent domain
 * can set, so [refreshCookie] does not accept it over a secure connection, not even right after the
 * update: its user signs in once more. The browser sends it to `/auth/refresh` alone, the path it was
 * set on, so only that route has to call this. A cookie of the plain name that another host set for
 * the whole domain stays, since only that domain can clear it, and is ignored.
 *
 * Over plain HTTP the plain name is the refresh cookie's own, so nothing is cleared there.
 *
 * @param secure The same value passed to [setRefreshCookie].
 */
internal fun ApplicationCall.clearOutdatedRefreshCookie(secure: Boolean) {
    if (secure && REFRESH_TOKEN_COOKIE in request.cookies.rawCookies) {
        response.expireRefreshCookie(REFRESH_TOKEN_COOKIE, OUTDATED_REFRESH_COOKIE_PATH, secure = true)
    }
}

/**
 * Have the browser drop the cookie called [name] on [path].
 *
 * @param secure Whether that cookie was set with `Secure`.
 */
private fun ApplicationResponse.expireRefreshCookie(name: String, path: String, secure: Boolean) {
    headers.append(
        HttpHeaders.SetCookie,
        renderSetCookieHeader(
            name = name,
            value = "",
            encoding = CookieEncoding.URI_ENCODING,
            path = path,
            secure = secure,
            httpOnly = true,
            maxAge = 0,
            extensions = mapOf("SameSite" to "Lax"),
            includeEncoding = false,
        ),
    )
}

/**
 * Read the refresh token from the request's cookies.
 *
 * When [secure], only the name with the `__Host-` prefix counts, which a browser holds at most once
 * for this host, so a cookie of the plain name, which another host may have planted, is ignored.
 *
 * Over plain HTTP a request can carry several cookies of the plain name, and the last one counts,
 * since that is how Ktor reads the header. Browsers put a cookie with a longer path first (RFC 6265
 * §5.4), so the cookie of this server, on [HOST_ONLY_COOKIE_PATH], wins over one that server 2.1.0 or
 * older left on `/auth/refresh`. Among cookies with paths of the same length, browsers put the oldest
 * first, so one that another host planted later wins over the server's own. Nothing prevents that
 * without `Secure`, and plain HTTP is for development only.
 *
 * @param secure The same value passed to [setRefreshCookie].
 * @return The token, or `null` when the cookie is absent or empty — the latter being how a
 *   cleared cookie looks to a browser that has not yet dropped it.
 * @throws io.ktor.server.plugins.BadRequestException when its value is not URL-encoded correctly.
 */
fun ApplicationRequest.refreshCookie(secure: Boolean): String? =
    decodedCookie(refreshCookieName(secure))?.takeIf { it.isNotBlank() }

/**
 * Convenience accessor for [refreshCookie] from a call.
 *
 * @param secure The same value passed to [setRefreshCookie].
 */
fun ApplicationCall.refreshCookie(secure: Boolean): String? = request.refreshCookie(secure)
