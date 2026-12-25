package cz.pizavo.omnisign.data.service

import eu.europa.esig.dss.spi.DSSSecurityProvider
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import java.io.InputStream
import java.security.KeyStore
import java.security.Signature

/**
 * The keys of a PKCS#12 or JKS file, whose elliptic curve signatures BouncyCastle makes.
 *
 * The JDK reads a key on a Brainpool curve or on secp256k1 out of the file and takes it for signing, but then
 * signs only on the NIST curves and fails with `Curve not supported`. BouncyCastle signs on all of them. It is
 * the provider that DSS uses too, so the signature is checked by the same code that made it.
 *
 * @param file The contents of the file, which are read and closed here.
 * @param protection The password of the file.
 */
internal class KeystoreFileToken(
	file: InputStream,
	protection: KeyStore.PasswordProtection,
) : Pkcs12SignatureToken(file, protection) {

	override fun getSignatureInstance(javaSignatureAlgorithm: String): Signature =
		if (ECDSA in javaSignatureAlgorithm) {
			Signature.getInstance(javaSignatureAlgorithm, DSSSecurityProvider.getSecurityProvider())
		} else {
			super.getSignatureInstance(javaSignatureAlgorithm)
		}

	private companion object {
		/** Part of the Java name of each ECDSA signature algorithm, with the plain encoding of its value included. */
		const val ECDSA = "ECDSA"
	}
}
