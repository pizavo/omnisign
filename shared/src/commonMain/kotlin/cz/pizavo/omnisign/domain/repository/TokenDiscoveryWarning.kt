package cz.pizavo.omnisign.domain.repository

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import kotlinx.serialization.Serializable

/**
 * Describes a per-token failure encountered during certificate discovery.
 *
 * @property tokenId Stable token identifier matching [cz.pizavo.omnisign.domain.service.TokenInfo.id].
 * @property tokenName Human-readable display name of the token.
 * @property message Locale-agnostic description of why the token could not be accessed, resolved to display text by the UI.
 * @property details Optional underlying exception message for deeper diagnostics. `null` in a server's answer outside
 *   development mode, where the server's log alone gives it.
 */
@Serializable
data class TokenDiscoveryWarning(
    val tokenId: String,
    val tokenName: String,
    val message: LocalizableText,
    val details: String? = null,
)
