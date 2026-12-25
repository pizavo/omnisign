package cz.pizavo.omnisign.data.repository

import org.bouncycastle.jcajce.provider.asymmetric.rsa.AlgorithmParametersSpi
import java.io.IOException
import java.security.spec.PSSParameterSpec

/**
 * Reads the parameters of an RSASSA-PSS signature as BouncyCastle does, but refuses a salt that is longer than the
 * largest key [LimitedKeyConverter] lets pass has bytes.
 *
 * No signature with such a salt can be valid. BouncyCastle would still make room for two salts of that length
 * before it looks at the signature, and a certificate of a few hundred bytes can name one of two gigabytes. What
 * bears the signature reads like anything else whose signature cannot be verified.
 */
class LimitedPssParameters : AlgorithmParametersSpi.PSS() {

	override fun engineInit(params: ByteArray) {
		super.engineInit(params)
		val saltLength = (engineGetParameterSpec(PSSParameterSpec::class.java) as PSSParameterSpec).saltLength
		if (saltLength > MAX_SALT_BYTES) throw IOException("The salt of $saltLength bytes is longer than any key.")
	}

	companion object {
		/** The most bytes that a salt may have, as many as an RSA modulus of 8192 bits. */
		private const val MAX_SALT_BYTES = 1024
	}
}
