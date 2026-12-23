package cz.pizavo.omnisign.auth

import kotlin.time.Instant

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
