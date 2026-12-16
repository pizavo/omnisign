package cz.pizavo.omnisign.domain.repository

import kotlinx.serialization.Serializable

/**
 * Result of a certificate discovery operation.
 *
 * [certificates] contains only the certificates that survived the caller's signing-capability
 * filter.  [tokenWarnings] carries one entry per token that could not be enumerated so that
 * callers can surface diagnostic information when the list is unexpectedly empty.
 * [lockedTokens] lists tokens that were skipped because they require a PIN that was not supplied
 * during silent discovery; the UI can offer to unlock them interactively.
 */
@Serializable
data class CertificateDiscoveryResult(
    val certificates: List<AvailableCertificateInfo>,
    val tokenWarnings: List<TokenDiscoveryWarning> = emptyList(),
    val lockedTokens: List<LockedTokenInfo> = emptyList(),
)
