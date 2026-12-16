package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a PIN-protected token that a listing could not unlock, so that its certificates are
 * missing: `--no-prompt` was set, or the PIN prompt was cancelled or did not unlock it.
 *
 * @property tokenId Stable identifier of the token.
 * @property tokenName Display name of the token.
 * @property tokenType Type of the token, such as `PKCS11`, named as for the certificates of a listing.
 */
@Serializable
data class JsonLockedToken(
	val tokenId: String,
	val tokenName: String,
	val tokenType: String,
)
