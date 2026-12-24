package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.service.crl.OnlineCRLSource
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.x509.revocation.crl.CRLToken

/**
 * DSS's [OnlineCRLSource], which asks for the revocation lists a certificate names only when [authorities]
 * vouches for the certificate's issuer. The addresses a trusted list gives for the chain are asked for any.
 *
 * @param dataLoader Downloads the revocation lists.
 * @property authorities Knows the chains of the operation this source belongs to.
 */
class AuthorityCheckedCrlSource(
	dataLoader: DataLoader,
	private val authorities: ProvenAuthorities,
) : OnlineCRLSource(dataLoader) {

	private val trustedListSource = object : OnlineCRLSource(dataLoader) {
		/** The addresses of the trusted list alone. */
		override fun getCRLAccessURLs(certificateToken: CertificateToken, alternativeUrls: List<String>): List<String> =
			alternativeUrls
	}

	/** The revocation list for [certificateToken], or `null` when no address may be asked for it. */
	override fun getRevocationToken(
		certificateToken: CertificateToken,
		issuerToken: CertificateToken,
		alternativeUrls: List<String>,
	): CRLToken? =
		if (authorities.vouchFor(certificateToken, issuerToken)) {
			super.getRevocationToken(certificateToken, issuerToken, alternativeUrls)
		} else {
			trustedListSource.getRevocationToken(certificateToken, issuerToken, alternativeUrls)
		}
}
