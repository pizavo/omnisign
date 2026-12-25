package cz.pizavo.omnisign.data.repository

import org.bouncycastle.crypto.CryptoServiceProperties
import org.bouncycastle.crypto.CryptoServicePurpose
import org.bouncycastle.crypto.CryptoServicesConstraints

/**
 * Checks the current [DocumentWork] before BouncyCastle verifies a signature.
 *
 * BouncyCastle asks its constraints before each cryptographic service it starts. DSS verifies the signature of a
 * certificate, an OCSP answer or a timestamp through it, and does so in loops that call nothing else back, such
 * as the search for the issuer of a certificate among all that bear the issuer's name.
 *
 * Only a verification is checked. A digest reports here from its constructor, where an [Error] would be taken for
 * a digest that BouncyCastle lacks, and in the initializer of a class would leave the class unusable until the
 * program ends.
 *
 * @param earlier The constraints that applied before, which keep their say.
 */
class VerificationWorkCheck(private val earlier: CryptoServicesConstraints) : CryptoServicesConstraints {

	override fun check(service: CryptoServiceProperties) {
		earlier.check(service)
		if (service.purpose == CryptoServicePurpose.VERIFYING) DocumentWork.current()?.check()
	}
}
