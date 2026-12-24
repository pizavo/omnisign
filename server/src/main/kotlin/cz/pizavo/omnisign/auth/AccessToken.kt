package cz.pizavo.omnisign.auth

/**
 * An access token minted by [JwtSessionService.issue].
 *
 * @property token The signed JWT.
 * @property expiresIn How long the token lasts, in seconds from its time of issue: the difference between its `exp` and
 *   `iat` claims.
 */
data class AccessToken(
    val token: String,
    val expiresIn: Long,
)
