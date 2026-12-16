package cz.pizavo.omnisign.auth

/**
 * Result of [PkceService.begin] — the parameters to append to the OAuth2 authorize URL.
 *
 * @property challenge Value of the `code_challenge` query parameter; base64url-encoded
 *   SHA-256 digest of the stored verifier.
 * @property method Value of the `code_challenge_method` query parameter. Always
 *   [PkceService.METHOD_S256] (`S256`).
 */
data class PkceChallenge(
    val challenge: String,
    val method: String,
)
