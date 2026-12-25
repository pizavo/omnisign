package cz.pizavo.omnisign.data.repository

import java.math.BigInteger
import java.security.Principal
import java.security.Provider
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * [certificate], which also checks the current [DocumentWork] whenever it is asked for the name of its holder or of
 * its issuer.
 *
 * A signature or a timestamp can name certificates by their issuers, and an OCSP answer names its signer. DSS
 * compares each such name with that of each certificate, in several places, and reads both names from their
 * encoding every time. That takes long for long names, and DSS calls nothing back but the certificate.
 *
 * Like any two certificates, this one and another are equal when their encodings are.
 */
class WorkCheckingCertificate(private val certificate: X509Certificate) : X509Certificate() {

	override fun getSubjectX500Principal(): X500Principal {
		DocumentWork.current()?.check()
		return certificate.subjectX500Principal
	}

	override fun getIssuerX500Principal(): X500Principal {
		DocumentWork.current()?.check()
		return certificate.issuerX500Principal
	}

	@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
	override fun getSubjectDN(): Principal = certificate.subjectDN

	@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
	override fun getIssuerDN(): Principal = certificate.issuerDN

	override fun getEncoded(): ByteArray = certificate.encoded

	override fun getTBSCertificate(): ByteArray = certificate.tbsCertificate

	override fun getVersion(): Int = certificate.version

	override fun getSerialNumber(): BigInteger = certificate.serialNumber

	override fun getNotBefore(): Date = certificate.notBefore

	override fun getNotAfter(): Date = certificate.notAfter

	override fun checkValidity() = certificate.checkValidity()

	override fun checkValidity(date: Date) = certificate.checkValidity(date)

	override fun getPublicKey(): PublicKey? = certificate.publicKey

	override fun getSignature(): ByteArray = certificate.signature

	override fun getSigAlgName(): String = certificate.sigAlgName

	override fun getSigAlgOID(): String = certificate.sigAlgOID

	override fun getSigAlgParams(): ByteArray? = certificate.sigAlgParams

	override fun verify(key: PublicKey) = certificate.verify(key)

	override fun verify(key: PublicKey, provider: String?) = certificate.verify(key, provider)

	override fun verify(key: PublicKey, provider: Provider?) = certificate.verify(key, provider)

	override fun getSubjectUniqueID(): BooleanArray? = certificate.subjectUniqueID

	override fun getIssuerUniqueID(): BooleanArray? = certificate.issuerUniqueID

	override fun getKeyUsage(): BooleanArray? = certificate.keyUsage

	override fun getExtendedKeyUsage(): List<String>? = certificate.extendedKeyUsage

	override fun getBasicConstraints(): Int = certificate.basicConstraints

	override fun getSubjectAlternativeNames(): Collection<List<*>>? = certificate.subjectAlternativeNames

	override fun getIssuerAlternativeNames(): Collection<List<*>>? = certificate.issuerAlternativeNames

	override fun hasUnsupportedCriticalExtension(): Boolean = certificate.hasUnsupportedCriticalExtension()

	override fun getCriticalExtensionOIDs(): Set<String>? = certificate.criticalExtensionOIDs

	override fun getNonCriticalExtensionOIDs(): Set<String>? = certificate.nonCriticalExtensionOIDs

	override fun getExtensionValue(oid: String?): ByteArray? = certificate.getExtensionValue(oid)

	override fun toString(): String = certificate.toString()

	companion object {
		private const val serialVersionUID = 1L
	}
}
