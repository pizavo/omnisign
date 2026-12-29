package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.pkcs.RSAPublicKey
import org.bouncycastle.asn1.ua.UAObjectIdentifiers
import org.bouncycastle.asn1.x509.DSAParameter
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.X509ObjectIdentifiers
import org.bouncycastle.asn1.x9.X962Parameters
import org.bouncycastle.asn1.x9.X9FieldID
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.jcajce.provider.asymmetric.dsa.DSAUtil
import org.bouncycastle.jcajce.provider.util.AsymmetricKeyInfoConverter
import java.security.PrivateKey
import java.security.PublicKey

/**
 * Reads the public keys of certificates as BouncyCastle's own [converter] for their algorithm does, except those
 * that [isTooCostly]. Such a key becomes an [UnusableKey].
 *
 * Reading a key and verifying one signature with it are single steps that nothing can end in the middle, and a
 * certificate decides how long they take: by the size of its numbers, or by a curve of its own. The limits let
 * every key pass that a certificate has in practice. Reading many keys takes long too, so it checks the current
 * [DocumentWork] before each.
 *
 * @param algorithm The name of the algorithm, as the JDK writes it.
 */
class LimitedKeyConverter(
	private val converter: AsymmetricKeyInfoConverter,
	private val algorithm: String,
	private val isTooCostly: (SubjectPublicKeyInfo) -> Boolean,
) : AsymmetricKeyInfoConverter {

	override fun generatePrivate(keyInfo: PrivateKeyInfo): PrivateKey? = converter.generatePrivate(keyInfo)

	/** The key of [keyInfo]. One that is not even well-formed is left to [converter], which refuses it. */
	override fun generatePublic(keyInfo: SubjectPublicKeyInfo): PublicKey? {
		DocumentWork.current()?.check()
		val tooCostly = runCatching { isTooCostly(keyInfo) }.getOrDefault(false)
		return if (tooCostly) UnusableKey(keyInfo, algorithm) else converter.generatePublic(keyInfo)
	}

	companion object {
		/** The most bits that the modulus of an RSA, DSA or Diffie-Hellman key may have. */
		private const val MAX_MODULUS_BITS = 8192

		/** The most bits that the public exponent of an RSA key may have, as FIPS 186-5 has it. */
		private const val MAX_EXPONENT_BITS = 256

		/** The most bits that a modulus may have with such an exponent. Java draws the line there as well. */
		private const val MAX_MODULUS_BITS_FOR_ANY_EXPONENT = 3072

		/** The most bits that the public exponent may have with a larger modulus. */
		private const val MAX_EXPONENT_BITS_OF_LARGE_KEY = 64

		/** The most bits that the order of the subgroup of a DSA key may have. */
		private const val MAX_SUBGROUP_BITS = 512

		/** The system properties in which BouncyCastle looks for the most bits a modulus may have. */
		private val MODULUS_PROPERTIES =
			listOf("org.bouncycastle.rsa.max_size", "org.bouncycastle.dsa.max_size", "org.bouncycastle.dh.max_size")

		/**
		 * The system property that has BouncyCastle, from 1.87 on, read a timestamp whose server signed it at another
		 * time than the one it states.
		 */
		private const val SIGNING_TIME_PROPERTY = "org.bouncycastle.tsp.allow_inconsistent_signing_time"

		/** The names of the algorithms whose keys are limited, and what makes a key of each too costly. */
		private val LIMITS: Map<ASN1ObjectIdentifier, Pair<String, (SubjectPublicKeyInfo) -> Boolean>> = buildMap {
			listOf(
				PKCSObjectIdentifiers.rsaEncryption,
				X509ObjectIdentifiers.id_ea_rsa,
				PKCSObjectIdentifiers.id_RSAES_OAEP,
			).forEach { put(it, "RSA" to ::isTooCostlyRsa) }
			put(PKCSObjectIdentifiers.id_RSASSA_PSS, "RSASSA-PSS" to ::isTooCostlyRsa)
			DSAUtil.dsaOids.forEach { put(it, "DSA" to ::isTooCostlyDsa) }
			listOf(PKCSObjectIdentifiers.dhKeyAgreement, X9ObjectIdentifiers.dhpublicnumber)
				.forEach { put(it, "DH" to ::isTooCostlyDiffieHellman) }
			put(X9ObjectIdentifiers.id_ecPublicKey, "EC" to ::isTooCostlyCurve)
			listOf(UAObjectIdentifiers.dstu4145le, UAObjectIdentifiers.dstu4145be)
				.forEach { put(it, "DSTU4145" to ::isTooCostlyUkrainianCurve) }
		}

		/**
		 * Prepare BouncyCastle once when an app starts, before anything uses DSS, PDFBox or the key of a token.
		 *
		 * This tells it the most bits a modulus may have, for the keys it reads outside a document operation, unless
		 * whoever runs the app has set a limit. And it does what [install] does while nothing uses a provider yet, so
		 * that nothing has to be exchanged later (see [installLimitedProvider]).
		 *
		 * It also has BouncyCastle go on reading timestamps in which the server wrote a signing time more than a minute
		 * away from the time of the timestamp, unless whoever runs the app decided otherwise. From 1.87 on it refuses
		 * them, and a document that holds one would lose it. Both times are the server's own, under its signature, and
		 * DSS goes by the time of the timestamp alone.
		 */
		fun installAtStart() {
			val settings = MODULUS_PROPERTIES.associateWith { "$MAX_MODULUS_BITS" } + (SIGNING_TIME_PROPERTY to "true")
			settings.filterKeys { System.getProperty(it) == null }
				.forEach { (name, value) -> System.setProperty(name, value) }
			install()
		}

		/**
		 * Have every certificate read through a [LimitedKeyConverter] from now on, where that is not so already.
		 *
		 * BouncyCastle keeps its converters in one place for the whole process, and each provider created puts the
		 * original ones back. So this first has DSS, PDFBox and BouncyCastle itself share one provider instead of
		 * creating their own later. Two operations that start at once do this one after the other.
		 */
		@Synchronized
		fun install() {
			val provider = installLimitedProvider()
			LIMITS.forEach { (identifier, limit) ->
				val converter = provider.getKeyInfoConverter(identifier)
				if (converter != null && converter !is LimitedKeyConverter) {
					val (algorithm, isTooCostly) = limit
					provider.addKeyInfoConverter(identifier, LimitedKeyConverter(converter, algorithm, isTooCostly))
				}
			}
		}

		/** Whether an RSA key has a modulus that is too large, or a public exponent too large for its modulus. */
		private fun isTooCostlyRsa(info: SubjectPublicKeyInfo): Boolean {
			val key = RSAPublicKey.getInstance(info.parsePublicKey())
			val modulus = key.modulus.bitLength()
			val anyExponent = modulus <= MAX_MODULUS_BITS_FOR_ANY_EXPONENT
			val maxExponent = if (anyExponent) MAX_EXPONENT_BITS else MAX_EXPONENT_BITS_OF_LARGE_KEY
			return modulus > MAX_MODULUS_BITS || key.publicExponent.bitLength() > maxExponent
		}

		/** Whether a DSA key has a modulus or a subgroup that is too large. */
		private fun isTooCostlyDsa(info: SubjectPublicKeyInfo): Boolean {
			val parameters = DSAParameter.getInstance(info.algorithm.parameters)
			return parameters.p.bitLength() > MAX_MODULUS_BITS || parameters.q.bitLength() > MAX_SUBGROUP_BITS
		}

		/** Whether one of the numbers that a Diffie-Hellman key works with, the modulus first, is too large. */
		private fun isTooCostlyDiffieHellman(info: SubjectPublicKeyInfo): Boolean =
			ASN1Sequence.getInstance(info.algorithm.parameters)
				.any { it is ASN1Integer && it.value.bitLength() > MAX_MODULUS_BITS }

		/**
		 * Whether an elliptic-curve key brings a curve of its own, instead of naming one, that takes too long to
		 * use: with an order larger than a curve over its field can have, or over a binary field of an even degree,
		 * for which BouncyCastle may never finish looking for a point.
		 */
		private fun isTooCostlyCurve(info: SubjectPublicKeyInfo): Boolean {
			val parameters = X962Parameters.getInstance(info.algorithm.parameters)
			if (parameters.isNamedCurve || parameters.isImplicitlyCA) return false
			val curve = ASN1Sequence.getInstance(parameters.parameters)
			val field = X9FieldID.getInstance(curve.getObjectAt(FIELD))
			val order = ASN1Integer.getInstance(curve.getObjectAt(ORDER)).value.bitLength()
			if (field.identifier == X9ObjectIdentifiers.prime_field) {
				return order > ASN1Integer.getInstance(field.parameters).value.bitLength() + 1
			}
			val degree = ASN1Integer.getInstance(ASN1Sequence.getInstance(field.parameters).first()).intValueExact()
			return degree % 2 == 0 || order > degree + 1
		}

		/** Whether a key for the Ukrainian DSTU 4145 brings a curve of its own instead of naming one. */
		private fun isTooCostlyUkrainianCurve(info: SubjectPublicKeyInfo): Boolean =
			ASN1Sequence.getInstance(info.algorithm.parameters).getObjectAt(0) !is ASN1ObjectIdentifier

		/** Where a curve's parameters hold its field. */
		private const val FIELD = 1

		/** Where a curve's parameters hold its order. */
		private const val ORDER = 4
	}
}
