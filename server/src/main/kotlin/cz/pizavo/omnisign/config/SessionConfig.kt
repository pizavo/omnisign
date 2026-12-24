package cz.pizavo.omnisign.config

/**
 * Configuration for the JWT session tokens issued to clients after a successful SSO login.
 *
 * [algorithm] defaults to [JwtAlgorithmType.HS512]. For most single-server OmniSign
 * deployments this is the correct choice — HS512 is fast, simple to configure, and
 * provides the same operational security as asymmetric alternatives when only one process
 * issues and validates tokens. See [JwtAlgorithmType] for a full comparison and for
 * guidance on when asymmetric algorithms (RS* / ES*) are appropriate.
 *
 * The HMAC signing secret is deliberately NOT a field on this class — see [ServerSecrets].
 * It is resolved at startup from the `OMNISIGN_JWT_SECRET` environment variable; YAML
 * cannot carry it (a YAML attempt to set `secret:` fails startup with an error pointing
 * at the env var). When `auth.enabled: true` the env var is required and must be at
 * least 64 bytes; when auth is disabled it may be omitted entirely and
 * [cz.pizavo.omnisign.auth.JwtSessionService] becomes inert.
 *
 * ## Access tokens and refresh tokens
 *
 * The server issues two distinct tokens on every login and every refresh:
 * - A short-lived **JWT access token** ([tokenExpirySeconds], default 5 minutes, but never past
 *   the end of the session) sent on every API call as `Authorization: Bearer <token>`.
 *   Self-contained, no DB lookup.
 * - A longer-lived **opaque refresh token** ([refreshTokenLifetimeSeconds], but never past
 *   the end of the session) stored server-side in the
 *   [cz.pizavo.omnisign.auth.RefreshTokenStore]. Used only against `/auth/refresh` and
 *   `/auth/logout`. Rotated on every refresh.
 *
 * A stolen access token is usable only until natural expiry (≤ 5 minutes). A stolen
 * refresh token works at most until both the thief and the legitimate user have refreshed: the
 * second of them presents a token that has been used, and unless that was only seconds ago, it
 * removes every refresh token of the login, whoever used it first (see
 * [cz.pizavo.omnisign.auth.RefreshTokenStore.rotate]).
 * Logout deletes every refresh token of the login from the store. Overall session lifetime is
 * bounded by [maxSessionSeconds], and so is every token's.
 *
 * Each of the three durations must be above zero, or the server does not start (see
 * [validateAuthConfig]).
 *
 * @property algorithm JWT signing algorithm. Defaults to [JwtAlgorithmType.HS512].
 * @property issuer JWT `iss` claim value.
 * @property audience JWT `aud` claim value.
 * @property tokenExpirySeconds Longest lifetime of an access token in seconds; one issued with less
 *   than that left of the session expires with the session. Defaults to 300 (5 min).
 *   Short by design: combined with the refresh-token rotation in
 *   [cz.pizavo.omnisign.auth.RefreshTokenStore], this bounds the blast radius of a
 *   stolen access token to a few minutes. Operators with non-refreshing clients should
 *   raise this to something the client can live with (e.g., 3600). A value above
 *   [maxSessionSeconds] has no more effect than that one, and the server warns of it at startup
 *   (see [shortenedAccessTokenWarning]).
 * @property refreshTokenLifetimeSeconds Longest lifetime of a refresh token in seconds.
 *   Defaults to 2 592 000 (30 days). Every login and every successful `/auth/refresh` issues
 *   a refresh token valid for `min(refreshTokenLifetimeSeconds, what is left of
 *   maxSessionSeconds)`, so neither the token nor the user's e-mail address and name stored
 *   with it outlive the session. A value below [maxSessionSeconds] ends a session that is not
 *   refreshed for that long; a value above it, like the default, changes nothing.
 * @property maxSessionSeconds How long, in seconds, a session lasts from the original SSO
 *   authentication (see [cz.pizavo.omnisign.auth.sessionEnd]), however often it is refreshed.
 *   Defaults to 28 800 (8 hours) — a typical workday. The session's access and refresh tokens
 *   expire with this window, so a refresh beyond it is rejected with
 *   `401 INVALID_REFRESH_TOKEN`, or with `401 SESSION_EXPIRED` for a token issued before the
 *   window was shortened or by a version that let tokens outlive it, and the user must
 *   re-authenticate via the IdP. An access token's `auth_time` claim (set on the initial login
 *   and preserved across refreshes) is checked against the window on every request as well, so a
 *   shorter one holds from the server's next start. Bounds how long a stolen
 *   access-token-plus-refresh-chain can keep working.
 */
data class SessionConfig(
    val algorithm: JwtAlgorithmType = JwtAlgorithmType.HS512,
    val issuer: String = "omnisign",
    val audience: String = "omnisign-api",
    val tokenExpirySeconds: Long = 300,
    val refreshTokenLifetimeSeconds: Long = 30L * 24 * 3600,
    val maxSessionSeconds: Long = 28_800,
)
