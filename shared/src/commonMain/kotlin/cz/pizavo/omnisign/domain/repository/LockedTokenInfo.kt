package cz.pizavo.omnisign.domain.repository

import kotlinx.serialization.Serializable

/**
 * A token that was discovered but could not be enumerated because it requires a PIN.
 *
 * Presented in the UI as an "unlock" action so the user can supply the PIN on demand
 * and have the token's certificates merged into the signing form.
 *
 * @property tokenId Stable token identifier matching [cz.pizavo.omnisign.domain.service.TokenInfo.id].
 * @property tokenName Human-readable display name of the token.
 * @property tokenTypeName Name of the [cz.pizavo.omnisign.domain.model.config.enums.TokenType].
 */
@Serializable
data class LockedTokenInfo(
    val tokenId: String,
    val tokenName: String,
    val tokenTypeName: String,
)
