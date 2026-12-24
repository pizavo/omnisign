package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.service.ocsp.OnlineOCSPSource
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPToken

/**
 * DSS's [OnlineOCSPSource], which asks the OCSP responders a certificate names only when [authorities]
 * vouches for the certificate's issuer. The addresses a trusted list gives for the chain are asked for any.
 *
 * @param dataLoader Sends the OCSP requests.
 * @property authorities Knows the chains of the operation this source belongs to.
 */
class AuthorityCheckedOcspSource(
	dataLoader: DataLoader,
	private val authorities: ProvenAuthorities,
) : OnlineOCSPSource(dataLoader) {

	private val trustedListSource = object : OnlineOCSPSource(dataLoader) {
		/** The addresses of the trusted list alone. */
		override fun getOCSPAccessURLs(certificateToken: CertificateToken, alternativeUrls: List<String>): List<String> =
			alternativeUrls
	}

	/** The OCSP response for [certificateToken], or `null` when no address may be asked for it. */
	override fun getRevocationToken(
		certificateToken: CertificateToken,
		issuerCertificateToken: CertificateToken,
		alternativeUrls: List<String>,
	): OCSPToken? =
		if (authorities.vouchFor(certificateToken, issuerCertificateToken)) {
			super.getRevocationToken(certificateToken, issuerCertificateToken, alternativeUrls)
		} else {
			trustedListSource.getRevocationToken(certificateToken, issuerCertificateToken, alternativeUrls)
		}
}
