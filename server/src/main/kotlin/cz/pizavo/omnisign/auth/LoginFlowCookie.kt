package cz.pizavo.omnisign.auth

import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.renderSetCookieHeader
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.response.ApplicationResponse
import java.security.MessageDigest
import kotlin.io.encoding.Base64

/**
 * Start of the name of every login cookie, after the `__Host-` prefix a `Secure` one carries;
 * [loginFlowCookieName] appends what tells one login's cookie from another's.
 */
private const val LOGIN_FLOW_COOKIE_PREFIX = "omnisign_login_"

/**
 * Name prefix a browser accepts only on a cookie the host itself set, with `Secure`, on `Path=/` and
 * without `Domain`.
 */
private const val HOST_ONLY_COOKIE_PREFIX = "__Host-"

/**
 * Value of every login cookie. The name alone ties a login to the browser, so the value only has to
 * be there.
 */
private const val LOGIN_FLOW_COOKIE_VALUE = "1"

/**
 * Path of every login cookie: the root, which the `__Host-` prefix requires.
 */
private const val LOGIN_FLOW_COOKIE_PATH = "/"

/**
 * Name of the cookie that ties the login with [state] to the browser that started it:
 * `omnisign_login_` followed by the SHA-256 digest of [state] in unpadded base64url, after the
 * prefix `__Host-` when the cookie is [secure].
 *
 * Each login has a cookie of its own rather than all of them sharing one, so that one browser can
 * run two logins at once, one per tab, as the web app allows: a shared cookie would hold only the
 * later login's `state`, and the earlier login would be refused on its return.
 *
 * A browser accepts a cookie whose name starts with `__Host-` only from the host itself, with
 * `Secure`, on `Path=/` and without `Domain`. Without the prefix, another host under the same
 * parent domain, such as a site on a sibling subdomain, could set a login cookie for the whole
 * domain, for a `state` it got by starting a login of its own, and so lead another person's browser
 * through that login after all. The prefix needs `Secure`, so a server reached over plain HTTP, as in
 * development, names its login cookies without it.
 *
 * @param state The OAuth2 `state` of the login.
 * @param secure Whether the cookie is set with `Secure`; see [setLoginFlowCookie].
 */
internal fun loginFlowCookieName(state: String, secure: Boolean): String =
    (if (secure) HOST_ONLY_COOKIE_PREFIX else "") + LOGIN_FLOW_COOKIE_PREFIX +
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode(MessageDigest.getInstance("SHA-256").digest(state.encodeToByteArray()))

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
 * - **`Secure`** when [secure], on the same terms as the refresh cookie (see [setRefreshCookie]),
 *   and then the name starts with `__Host-`, so that no other host can plant the cookie (see
 *   [loginFlowCookieName]).
 * - **`SameSite=Lax`** — the identity provider sends the browser back with a top-level navigation
 *   from its own site, which carries a `Lax` cookie but not a `Strict` one. That holds for the
 *   `GET` the callback answers; a provider returning with `response_mode=form_post` posts it from
 *   its own site instead, and a `Lax` cookie does not come along with that `POST`.
 * - **`Path=/`** — which the `__Host-` prefix requires. The cookie therefore goes along with every
 *   request to this host while it lives, not to the callback alone, and it holds nothing but the
 *   mark that this browser started the login. It reaches the callback wherever the server's
 *   external URL puts it, under a path prefix too.
 * - **`Max-Age`** — [LOGIN_FLOW_TTL], the lifetime of the `state` it stands for, after which the
 *   callback refuses the `state` anyway.
 * - **Host-only** (no `Domain`) — it is sent to the exact host that set it.
 *
 * @param state The OAuth2 `state` of the login being started.
 * @param secure Whether to set `Secure` and the `__Host-` prefix; `true` whenever the deployment
 *   terminates TLS itself or sits behind a proxy that does.
 */
fun ApplicationResponse.setLoginFlowCookie(state: String, secure: Boolean) {
    headers.append(
        HttpHeaders.SetCookie,
        renderSetCookieHeader(
            name = loginFlowCookieName(state, secure),
            value = LOGIN_FLOW_COOKIE_VALUE,
            encoding = CookieEncoding.URI_ENCODING,
            maxAge = LOGIN_FLOW_TTL.inWholeSeconds.toInt(),
            path = LOGIN_FLOW_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
            includeEncoding = false,
        ),
    )
}

/**
 * Clear the cookie [setLoginFlowCookie] wrote for the login with [state], once the callback has
 * accepted it. [secure] must be the value the cookie was set with, or the browser takes this for
 * another cookie and keeps the original until it expires.
 *
 * @param state The OAuth2 `state` of the login the callback accepted.
 * @param secure The same value passed to [setLoginFlowCookie].
 */
fun ApplicationResponse.clearLoginFlowCookie(state: String, secure: Boolean) {
    headers.append(
        HttpHeaders.SetCookie,
        renderSetCookieHeader(
            name = loginFlowCookieName(state, secure),
            value = "",
            encoding = CookieEncoding.URI_ENCODING,
            maxAge = 0,
            path = LOGIN_FLOW_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
            includeEncoding = false,
        ),
    )
}

/**
 * Whether this request carries the cookie [setLoginFlowCookie] wrote for the login with [state].
 * When [secure], only the name with the `__Host-` prefix counts, so a cookie of the same name
 * without it, which another host may have planted, is ignored.
 *
 * @param state The OAuth2 `state` the callback returned.
 * @param secure The same value passed to [setLoginFlowCookie].
 * @return `false` when the cookie is absent or blank, a blank one being how a cleared cookie looks
 *   to a browser that has not yet dropped it.
 * @throws io.ktor.server.plugins.BadRequestException when its value is not URL-encoded correctly.
 */
fun ApplicationRequest.hasLoginFlowCookie(state: String, secure: Boolean): Boolean =
    !decodedCookie(loginFlowCookieName(state, secure)).isNullOrBlank()
