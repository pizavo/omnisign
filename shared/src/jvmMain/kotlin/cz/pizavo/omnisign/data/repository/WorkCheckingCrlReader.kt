package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.crl.CRLBinary
import eu.europa.esig.dss.crl.CRLUtils
import eu.europa.esig.dss.crl.CRLValidity
import eu.europa.esig.dss.crl.ICRLUtils
import eu.europa.esig.dss.crl.stream.impl.CRLUtilsStreamImpl
import eu.europa.esig.dss.model.x509.CertificateToken
import java.math.BigInteger
import java.security.cert.X509CRLEntry

/**
 * DSS's own reader of revocation lists, which also checks the current [DocumentWork] before it verifies a list or
 * looks for a certificate in one.
 *
 * DSS verifies every list that a document holds for each certificate that it may concern, with the key of the
 * certificate's issuer. It does so with a provider of Java's, which tells nobody, so [VerificationWorkCheck] does
 * not see it. How long one list takes depends on that key.
 */
class WorkCheckingCrlReader : CRLUtilsStreamImpl() {

	override fun buildCRLValidity(crlBinary: CRLBinary, issuerToken: CertificateToken): CRLValidity {
		DocumentWork.current()?.check()
		return super.buildCRLValidity(crlBinary, issuerToken)
	}

	override fun getRevocationInfo(crlValidity: CRLValidity, serialNumber: BigInteger): X509CRLEntry? {
		DocumentWork.current()?.check()
		return super.getRevocationInfo(crlValidity, serialNumber)
	}

	companion object {
		/** Where DSS keeps the one reader that all of it uses. It offers no way to set another. */
		private val reader = CRLUtils::class.java.declaredFields.single { it.type == ICRLUtils::class.java }
			.apply { isAccessible = true }

		/** Have DSS read all revocation lists through this from now on, unless something else has set a reader. */
		fun install() {
			if (reader.get(null)?.javaClass == CRLUtilsStreamImpl::class.java) reader.set(null, WorkCheckingCrlReader())
		}
	}
}
