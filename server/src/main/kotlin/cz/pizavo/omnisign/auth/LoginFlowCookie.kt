package cz.pizavo.omnisign.auth

import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.renderSetCookieHeader
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.response.ApplicationResponse
import java.security.MessageDigest
import kotlin.io.encoding.Base64

/**
 * Start of the name of every login cookie; [loginFlowCookieName] appends what tells one login's
 * cookie from another's.
 */
private const val LOGIN_FLOW_COOKIE_PREFIX = "omnisign_login_"

/**
 * Value of every login cookie. The name alone ties a login to the browser, so the value only has to
 * be there.
 */
private const val LOGIN_FLOW_COOKIE_VALUE = "1"

/**
 * Name of the cookie that ties the login with [state] to the browser that started it:
 * `omnisign_login_` followed by the SHA-256 digest of [state] in unpadded base64url.
 *
 * Each login has a cookie of its own rather than all of them sharing one, so that one browser can
 * run two logins at once, one per tab, as the web app allows: a shared cookie would hold only the
 * later login's `state`, and the earlier login would be refused on its return.
 *
 * @param state The OAuth2 `state` of the login.
 */
internal fun loginFlowCookieName(state: String): String =
    LOGIN_FLOW_COOKIE_PREFIX + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        .encode(MessageDigest.getInstance("SHA-256").digest(state.encodeToByteArray()))

/**
 * Path the login cookies of a provider are scoped to: the path of [callbackUrl], the callback URL
 * the identity provider returns the browser to, including the prefix of a server reached under one.
 * The browser then sends the cookie to that callback and to no other route.
 *
 * @param callbackUrl The provider's redirect URI, as registered at the identity provider.
 */
internal fun loginFlowCookiePath(callbackUrl: String): String = Url(callbackUrl).encodedPath

/**
 * Write the cookie that ties the login with [state] to this browser, on the response that sends the
 * browser on to the identity provider.
 *
 * The `state` alone proves only that this server issued it. Anyone may start a login at
 * `/auth/redirect`, sign in as themselves, stop before the callback, and lead another person's
 * browser to the callback URL, which would then complete the login there and sign that person in
 * under the other's account (login CSRF, RFC 9700 §4.7.1). The callback therefore also requires
 * this cookie (see [hasLoginFlowCookie]), which only the browser that started the login holds.
 *
 * Attributes, and why each one:
 *
 * - **`HttpOnly`** — no script needs it.
 * - **`Secure`** when [secure], on the same terms as the refresh cookie (see [setRefreshCookie]).
 * - **`SameSite=Lax`** — the identity provider sends the browser back with a top-level navigation
 *   from its own site, which carries a `Lax` cookie but not a `Strict` one. That holds for the
 *   `GET` the callback answers; a provider returning with `response_mode=form_post` posts it from
 *   its own site instead, and a `Lax` cookie does not come along with that `POST`.
 * - **`Path`** — [path], from [loginFlowCookiePath], so the cookie goes to the callback alone.
 * - **`Max-Age`** — [LOGIN_FLOW_TTL], the lifetime of the `state` it stands for, after which the
 *   callback refuses the `state` anyway.
 * - **Host-only** (no `Domain`) — it is sent to the exact host that set it.
 *
 * @param state The OAuth2 `state` of the login being started.
 * @param path The callback's path, from [loginFlowCookiePath].
 * @param secure Whether to set `Secure`; `true` whenever the deployment terminates TLS itself or
 *   sits behind a proxy that does.
 */
fun ApplicationResponse.setLoginFlowCookie(state: String, path: String, secure: Boolean) {
    headers.append(
        HttpHeaders.SetCookie,
        renderSetCookieHeader(
            name = loginFlowCookieName(state),
            value = LOGIN_FLOW_COOKIE_VALUE,
            encoding = CookieEncoding.URI_ENCODING,
            maxAge = LOGIN_FLOW_TTL.inWholeSeconds.toInt(),
            path = path,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
            includeEncoding = false,
        ),
    )
}

/**
 * Clear the cookie [setLoginFlowCookie] wrote for the login with [state], once the callback has
 * accepted it. [path] and [secure] must be the values the cookie was set with, or the browser takes
 * this for another cookie and keeps the original until it expires.
 *
 * @param state The OAuth2 `state` of the login the callback accepted.
 * @param path The callback's path, from [loginFlowCookiePath].
 * @param secure The same value passed to [setLoginFlowCookie].
 */
fun ApplicationResponse.clearLoginFlowCookie(state: String, path: String, secure: Boolean) {
    headers.append(
        HttpHeaders.SetCookie,
        renderSetCookieHeader(
            name = loginFlowCookieName(state),
            value = "",
            encoding = CookieEncoding.URI_ENCODING,
            maxAge = 0,
            path = path,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
            includeEncoding = false,
        ),
    )
}

/**
 * Whether this request carries the cookie [setLoginFlowCookie] wrote for the login with [state].
 *
 * @return `false` when the cookie is absent or blank, a blank one being how a cleared cookie looks
 *   to a browser that has not yet dropped it.
 */
fun ApplicationRequest.hasLoginFlowCookie(state: String): Boolean =
    !cookies[loginFlowCookieName(state)].isNullOrBlank()
