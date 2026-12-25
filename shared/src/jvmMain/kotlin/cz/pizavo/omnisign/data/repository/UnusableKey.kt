package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import java.security.PublicKey

/**
 * Stands for the public key of a certificate when using that key would take too long (see [LimitedKeyConverter]).
 * Nothing can be verified with it, so its certificate signed nothing.
 *
 * It is a key rather than an error because DSS stops reading the certificates of a signature at the first one it
 * cannot read, and those that follow would be missing from the report.
 *
 * DSS tells keys apart by their encoding. BouncyCastle and the JDK would read the key itself out of an encoding
 * they know, so this one names an algorithm that does not exist and carries the real one as its parameters, and
 * it has no format.
 *
 * @param info The key as the certificate gives it.
 * @param algorithm The name of the key's algorithm, by which DSS judges the certificate.
 */
class UnusableKey(info: SubjectPublicKeyInfo, private val algorithm: String) : PublicKey {

	private val encoding =
		SubjectPublicKeyInfo(AlgorithmIdentifier(NO_ALGORITHM, info.algorithm), info.publicKeyData.bytes).encoded

	override fun getAlgorithm(): String = algorithm

	override fun getFormat(): String? = null

	override fun getEncoded(): ByteArray = encoding.copyOf()

	override fun equals(other: Any?): Boolean = other is UnusableKey && encoding.contentEquals(other.encoding)

	override fun hashCode(): Int = encoding.contentHashCode()

	override fun toString(): String = "$algorithm key that takes too long to use"

	companion object {
		private const val serialVersionUID = 1L

		/** The object identifier that stands for none. */
		private val NO_ALGORITHM = ASN1ObjectIdentifier("0.0")
	}
}
