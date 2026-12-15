package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.offeredForSigning

/**
 * Use case for loading certificates from a user-selected PKCS#12 file.
 *
 * Delegates to [SigningRepository.loadCertificatesFromFile], which prompts
 * the user for the file password and returns the certificates found in it. Of those, only the ones
 * that can sign are handed on, in signing order ([offeredForSigning]), as [ListCertificatesUseCase]
 * hands on the ones it discovers, so a file never offers a certificate that can only encrypt.
 */
class LoadFileCertificatesUseCase(
    private val signingRepository: SigningRepository,
) {
    /**
     * Open a PKCS#12 file at [filePath], prompt for its password, and return signing-capable certificates,
     * best first.
     *
     * @param filePath Absolute path to the PKCS#12 (.p12 / .pfx) file.
     * @return The file's certificates that can sign, in signing order, which is empty when it has
     *   none, or an error.
     */
    suspend operator fun invoke(filePath: String): OperationResult<List<AvailableCertificateInfo>> =
        signingRepository.loadCertificatesFromFile(filePath).map { it.offeredForSigning() }
}
