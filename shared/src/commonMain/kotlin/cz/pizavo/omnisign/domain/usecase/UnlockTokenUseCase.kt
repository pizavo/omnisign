package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.offeredForSigning

/**
 * Use case for unlocking a PIN-protected token interactively.
 *
 * Delegates to [SigningRepository.unlockToken], which prompts the user for
 * a PIN via the platform [cz.pizavo.omnisign.platform.PasswordCallback] and
 * returns the certificates found on the token. Of those, only the ones that can sign are handed
 * on, in signing order ([offeredForSigning]), as [ListCertificatesUseCase] hands on the ones it
 * discovers, so a token unlocked on demand never offers a certificate that can only encrypt.
 */
class UnlockTokenUseCase(
    private val signingRepository: SigningRepository,
) {
    /**
     * Unlock the token identified by [tokenId] and return its signing-capable certificates, best
     * first.
     *
     * @param tokenId Stable identifier from [cz.pizavo.omnisign.domain.repository.LockedTokenInfo.tokenId].
     * @return The token's certificates that can sign, in signing order, which is empty when it has
     *   none, or an error.
     */
    suspend operator fun invoke(tokenId: String): OperationResult<List<AvailableCertificateInfo>> =
        signingRepository.unlockToken(tokenId).map { it.offeredForSigning() }
}

