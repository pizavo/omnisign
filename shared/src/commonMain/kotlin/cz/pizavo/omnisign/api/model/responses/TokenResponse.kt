package cz.pizavo.omnisign.api.model.responses

import kotlinx.serialization.Serializable

/**
 * Response body returned on a successful login by `GET /auth/callback/{provider}`, unless the login
 * began with a `returnTo`, and by `POST /auth/exchange`, which redeems the hand-off code such a login
 * ends with, as the web app does; and on a successful refresh by `POST /auth/refresh`.
 *
 * Clients should:
 * - Keep [token] in memory and include it as `Authorization: Bearer <token>` on further
 *   API requests.
 * - Keep [refreshToken] in memory as well, or in a native client in the credential store of the
 *   operating system, and POST it as the body of `/auth/refresh` shortly before [token] expires.
 *   Never keep it in a browser's `localStorage`, where any script injected into the page can read
 *   it: a page that was reloaded refreshes without a body instead, with the `HttpOnly` cookie that
 *   `/auth/exchange` and `/auth/refresh` set, which no script can read.
 * - Keep only the newest [refreshToken] and send each one once: every refresh answers with a new one
 *   and uses up the old. A used token sent again more than ten seconds later ends the login, because
 *   it may have been stolen. A stolen refresh token thus only works until the legitimate user next
 *   refreshes.
 *
 * @property token Signed JWT access token. Short-lived — the server's
 *   `auth.session.tokenExpirySeconds`, 5 minutes by default, but never past the end of the
 *   session; use [refreshToken] to mint a fresh one. Read [expiresIn] rather than assuming the
 *   default.
 * @property refreshToken Opaque, server-side-stored refresh token. Valid for the server's
 *   `auth.session.refreshTokenLifetimeSeconds`, 30 days by default, but never past the end of
 *   the session, `auth.session.maxSessionSeconds` after the login, 8 hours by default. Sent
 *   only to `/auth/refresh` and `/auth/logout`.
 * @property expiresIn Access-token lifetime in seconds from the time of issue, which is shorter than
 *   usual when the session ends sooner.
 * @property user Identity of the authenticated user.
 */
@Serializable
data class TokenResponse(
    val token: String,
    val refreshToken: String,
    val expiresIn: Long,
    val user: SessionResponse,
)
