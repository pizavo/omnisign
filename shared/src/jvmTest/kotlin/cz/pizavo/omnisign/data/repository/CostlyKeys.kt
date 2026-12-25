package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.RSAPublicKey
import org.bouncycastle.asn1.ua.DSTU4145NamedCurves
import org.bouncycastle.asn1.ua.DSTU4145ECBinary
import org.bouncycastle.asn1.ua.DSTU4145Params
import org.bouncycastle.asn1.ua.UAObjectIdentifiers
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.DSAParameter
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.ECNamedCurveTable
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import java.math.BigInteger
import java.util.Random

/**
 * Makes public keys of chosen sizes, as a certificate holds them, for the specs of [LimitedKeyConverter].
 *
 * Nobody has the private keys. Only the keys of [rsa] and those on a curve are such as BouncyCastle accepts.
 */
class CostlyKeys {

	private val random = Random(7)

	/** An RSA key with a modulus and a public exponent of these many bits. */
	fun rsa(
		modulusBits: Int = 2048,
		exponentBits: Int = 17,
		algorithm: ASN1ObjectIdentifier = PKCSObjectIdentifiers.rsaEncryption,
	): SubjectPublicKeyInfo {
		val modulus = generateSequence { number(modulusBits) }.first { it.gcd(SMALL_PRIMES) == BigInteger.ONE }
		return SubjectPublicKeyInfo(
			AlgorithmIdentifier(algorithm, DERNull.INSTANCE), RSAPublicKey(modulus, number(exponentBits)),
		)
	}

	/** A DSA key with a modulus and a subgroup of these many bits. */
	fun dsa(modulusBits: Int, subgroupBits: Int): SubjectPublicKeyInfo = SubjectPublicKeyInfo(
		AlgorithmIdentifier(
			X9ObjectIdentifiers.id_dsa, DSAParameter(number(modulusBits), number(subgroupBits), BigInteger.TWO),
		),
		ASN1Integer(BigInteger.TWO),
	)

	/** A Diffie-Hellman key whose parameters are numbers of these many [bits]. */
	fun diffieHellman(algorithm: ASN1ObjectIdentifier, vararg bits: Int): SubjectPublicKeyInfo = SubjectPublicKeyInfo(
		AlgorithmIdentifier(algorithm, DERSequence(bits.map { ASN1Integer(number(it)) }.toTypedArray<ASN1Encodable>())),
		ASN1Integer(BigInteger.TWO),
	)

	/** A key on the curve [name], which it gives by name. */
	fun onNamedCurve(name: String): SubjectPublicKeyInfo = SubjectPublicKeyInfo(
		AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, ECNamedCurveTable.getOID(name)),
		ECNamedCurveTable.getByName(name).g.getEncoded(false),
	)

	/** A key on the curve [name] that spells the curve out, and gives it an order of [orderBits], if any. */
	fun onOwnCurve(name: String, orderBits: Int? = null): SubjectPublicKeyInfo {
		val curve = ECNamedCurveTable.getByName(name)
		val parameters = ASN1Sequence.getInstance(curve.toASN1Primitive()).toArray()
		orderBits?.let { parameters[ORDER] = ASN1Integer(number(it)) }
		return SubjectPublicKeyInfo(
			AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, DERSequence(parameters)), curve.g.getEncoded(false),
		)
	}

	/** A key for the Ukrainian DSTU 4145 on a curve of that standard, given by [name] or spelt out. */
	fun ukrainian(named: Boolean): SubjectPublicKeyInfo {
		val identifier = DSTU4145NamedCurves.getOIDs().first()
		val curve = DSTU4145NamedCurves.getByOID(identifier)
		val parameters = if (named) DSTU4145Params(identifier) else DSTU4145Params(DSTU4145ECBinary(curve))
		return SubjectPublicKeyInfo(
			AlgorithmIdentifier(UAObjectIdentifiers.dstu4145le, parameters), DEROctetString(ByteArray(21) { 1 }),
		)
	}

	/** An odd number of exactly [bits] bits. */
	private fun number(bits: Int): BigInteger = BigInteger(bits, random).setBit(bits - 1).setBit(0)

	companion object {
		/** Where a curve's parameters hold its order. */
		private const val ORDER = 4

		/** The product of the primes up to 751, none of which BouncyCastle accepts as a factor of a modulus. */
		private val SMALL_PRIMES = (2..751).filter { number -> (2 until number).none { number % it == 0 } }
			.fold(BigInteger.ONE) { product, prime -> product * prime.toBigInteger() }
	}
}
