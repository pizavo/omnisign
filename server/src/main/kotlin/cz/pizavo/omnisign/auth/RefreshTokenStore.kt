package cz.pizavo.omnisign.auth

import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Server-side store of opaque refresh tokens issued alongside JWT access tokens.
 *
 * The refresh token is the long-lived half of the two-token OAuth2-style session model:
 * the JWT access token is short-lived (5 minutes by default) and fully self-contained,
 * while the refresh token lasts as long as the session at most (8 hours by default) and is
 * persisted here. Clients never send the refresh token to API routes — only to
 * `/auth/refresh` (to mint a fresh access token + a rotated refresh token) and
 * `/auth/logout` (to invalidate the session).
 *
 * The tokens of one login form a chain: [issue] starts it, and each [rotate] exchanges its newest
 * token for the next. The store remembers which login a token belongs to, and keeps a used token
 * until it would have expired, so it can tell a token that comes back after its use from one it
 * never issued (RFC 9700 §4.14.2).
 *
 * Two pluggability levels:
 *
 * - **Within SQL backends** — the initial implementation
 *   [ExposedRefreshTokenStore] uses Exposed + SQLite; swapping to Postgres/MySQL is a
 *   JDBC URL + driver-dependency change with no code touch.
 * - **Beyond SQL** — implement this interface (e.g., `RedisRefreshTokenStore`) and
 *   change one Koin binding; consumers of the store see no difference.
 *
 * All methods are suspending so backing stores can use coroutine-friendly I/O.
 */
interface RefreshTokenStore {

    /**
     * Start a login: mint the first refresh token of a new one for [principal], valid for [ttl].
     *
     * Generates a cryptographically random opaque token, persists its binding to the
     * supplied principal fields and computed expiry, and returns the result. This is the
     * only point at which the plaintext token is available — implementations are free to
     * persist a one-way digest of it instead (see [ExposedRefreshTokenStore]), so callers
     * must hand the returned value to the client rather than expecting to read it back.
     * The principal's `authTime` is stored alongside so it can be carried into the JWT
     * minted on the next `/auth/refresh` call (preserving the original SSO
     * authentication time across refreshes, so that
     * [SessionConfig.maxSessionSeconds][cz.pizavo.omnisign.config.SessionConfig.maxSessionSeconds]
     * bounds the whole session).
     *
     * @param principal The authenticated user.
     * @param ttl How long the refresh token remains valid before being prunable.
     * @return The persisted [RefreshToken] including its opaque token string.
     */
    suspend fun issue(principal: AuthenticatedPrincipal, ttl: Duration): RefreshToken

    /**
     * Atomically exchange [token] for its successor in the same login.
     *
     * This implements **rotation**: a token can be used exactly once, and a used one is refused.
     * When it comes back all the same, two parties hold tokens of one login, and nobody can say
     * which of them is the thief. Every token of that login is therefore removed and a warning
     * logged, so that whoever stole one is out at the latest when the other party refreshes, and
     * the user signs in again. A used token is only refused, with the login left alone, when:
     *
     * - it was used no more than ten seconds ago, since two tabs of a browser may refresh with
     *   their shared cookie at once. The price is that a theft goes unnoticed when both parties
     *   refresh within those seconds; or
     * - [cookieToken] is a token of the same login that is still valid, or was used no more than ten
     *   seconds ago. The tabs of a browser share the cookie, but each keeps its own token in
     *   memory, which is a used one as soon as another tab has refreshed. A tab that sends it has
     *   the cookie with the valid successor sent along and refreshes with that next, unless a third
     *   request has used that one in the same moment. The exception gives nothing away: whoever
     *   sends the valid successor holds it already and could simply use it, while a thief who has
     *   only the used token cannot name it. Nor does it hide a thief who refreshed first, because
     *   then the token in the cookie has been used, too, and counts for ten seconds only.
     *
     * A used token is recognised for as long as its login has a valid one, even when it would have
     * expired sooner itself.
     *
     * The caller learns only that the token was refused, not why, and should tell the client no more.
     *
     * @param token The opaque refresh token presented by the client.
     * @param cookieToken The refresh token in the request's cookie, or `null` when it has none. It
     *   is only looked at to tell whose request this is, and is not used up.
     * @param ttl How long the successor for the given user remains valid, or `null` when the
     *   session is over, which removes every token of the login.
     * @return The user and the successor, or `null` when the token is unknown, expired, or has
     *   already been used.
     */
    suspend fun rotate(
        token: String,
        cookieToken: String? = null,
        ttl: (AuthenticatedPrincipal) -> Duration?,
    ): RotatedRefreshToken?

    /**
     * Delete every refresh token of the login [token] belongs to, whether or not [token] itself
     * has been used.
     *
     * Used by `/auth/logout`. Idempotent — an unknown token, or one of a login already deleted,
     * returns `false` without error.
     *
     * @return `true` when a login was deleted, `false` when the token was not in the store.
     */
    suspend fun deleteLogin(token: String): Boolean

    /**
     * Delete every refresh token issued to [userId].
     *
     * Used to implement "log out of all my devices" / forced-revocation flows.
     *
     * @return The number of rows deleted.
     */
    suspend fun deleteAllFor(userId: String): Int

    /**
     * Delete every refresh token whose expiry is in the past.
     *
     * [rotate] already rejects an expired row lazily, so this never affects whether a token is
     * accepted — it only bounds how many dead rows the store carries. A background cycle
     * launched at boot (when auth is configured) calls it once immediately and then hourly; see
     * `Application.launchSessionStorePruneIfNeeded`.
     *
     * @return The number of rows pruned.
     */
    suspend fun pruneExpired(): Int
}

/**
 * A refresh token returned by [RefreshTokenStore.issue].
 *
 * @property token The opaque refresh token string returned to the client. 256+ bits of
 *   entropy; treat as a bearer credential.
 * @property expiresAt Instant after which the token is no longer valid; [RefreshTokenStore.rotate]
 *   returns `null` once this is in the past.
 */
data class RefreshToken(
    val token: String,
    val expiresAt: Instant,
)
