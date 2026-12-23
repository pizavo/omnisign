package cz.pizavo.omnisign.auth

/**
 * What [RefreshTokenStore.rotate] answers for a refresh token it accepted.
 *
 * @property principal The user whose login the token belongs to, with the `authTime` of the original
 *   SSO authentication.
 * @property successor The token that replaces the one just used, or `null` when the session is over,
 *   in which case every token of the login has been removed.
 */
data class RotatedRefreshToken(
    val principal: AuthenticatedPrincipal,
    val successor: RefreshToken?,
)
