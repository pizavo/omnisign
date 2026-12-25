package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlChainItem
import eu.europa.esig.dss.diagnostic.jaxb.XmlDiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlRevocation
import eu.europa.esig.dss.diagnostic.jaxb.XmlSignature
import eu.europa.esig.dss.diagnostic.jaxb.XmlSigningCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlTimestamp
import eu.europa.esig.dss.diagnostic.jaxb.XmlTrusted
import eu.europa.esig.dss.model.x509.CertificateToken
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v1CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Date
import kotlin.time.Duration

/**
 * Verifies which trusted certificates count as no certificate authority, and what [vouchedForByNonAuthority]
 * finds to rest on one of them. The diagnostic data is made by hand; [TrustedNonAuthorityTest] checks the
 * verdicts on real documents.
 */
class NonAuthorityAnchorsTest : FunSpec({

	/** A new key pair. */
	fun newKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

	/**
	 * A self-signed certificate of version 3 for [name] and [key], with the basic constraints [constraints] and
	 * the key usage [usage], each left out when `null`.
	 */
	fun certificate(
		constraints: BasicConstraints?,
		usage: Int? = null,
		name: String = "Somebody",
		key: KeyPair = newKey(),
	): CertificateToken {
		val subject = X500Name("CN=$name")
		val serialNumber = BigInteger.valueOf(System.nanoTime())
		val holder = JcaX509v3CertificateBuilder(subject, serialNumber, Date(0), Date(1_000), subject, key.public)
			.apply {
				constraints?.let { addExtension(Extension.basicConstraints, true, it) }
				usage?.let { addExtension(Extension.keyUsage, true, KeyUsage(it)) }
			}
			.build(JcaContentSignerBuilder("SHA256withECDSA").build(key.private))
		return CertificateToken(JcaX509CertificateConverter().getCertificate(holder))
	}

	test("a certificate is an authority when its extensions say so, or when it is too old to have any") {
		val key = newKey()
		val subject = X500Name("CN=Old")
		val old = JcaX509v1CertificateBuilder(subject, BigInteger.ONE, Date(0), Date(1_000), subject, key.public)
			.build(JcaContentSignerBuilder("SHA256withECDSA").build(key.private))

		listOf(
			certificate(BasicConstraints(true)),
			certificate(BasicConstraints(true), KeyUsage.keyCertSign or KeyUsage.digitalSignature),
			CertificateToken(JcaX509CertificateConverter().getCertificate(old)),
		).forEach { nonAuthoritiesAmong(listOf(it)) shouldBe emptySet() }

		listOf(
			certificate(null),
			certificate(null, KeyUsage.keyCertSign),
			certificate(BasicConstraints(false)),
			certificate(BasicConstraints(false), KeyUsage.keyCertSign),
			certificate(BasicConstraints(true), KeyUsage.digitalSignature),
		).forEach { nonAuthoritiesAmong(listOf(it)) shouldBe setOf(it.entityKey.asXmlId()) }
	}

	test("the trusted certificates of one key and name count together, and one authority among them is enough") {
		val key = newKey()
		val person = certificate(BasicConstraints(false), key = key)
		val authority = certificate(BasicConstraints(true), key = key)
		val otherName = certificate(BasicConstraints(true), name = "Somebody else", key = key)

		nonAuthoritiesAmong(listOf(person, authority)) shouldBe emptySet()
		nonAuthoritiesAmong(listOf(person, otherName)) shouldBe setOf(person.entityKey.asXmlId())
	}

	/** The certificate [entity], trusted when [trusted], under the certificates [issuers]. */
	fun chained(entity: String, vararg issuers: XmlCertificate, trusted: Boolean = false) = XmlCertificate().apply {
		setId("C-$entity")
		entityKey = entity
		this.trusted = XmlTrusted().apply { isValue = trusted }
		certificateChain = issuers.map { issuer -> XmlChainItem().apply { certificate = issuer } }
	}

	/** What rests on the person in a document whose signature, timestamp and revocation data [signer] signed. */
	fun restingOnPerson(signer: XmlCertificate?, listed: Boolean = false): Set<String> {
		val by = signer?.let { XmlSigningCertificate().apply { certificate = it } }
		val data = XmlDiagnosticData().apply {
			signatures = listOf(XmlSignature().apply { setId("S"); signingCertificate = by })
			usedTimestamps = listOf(XmlTimestamp().apply { setId("T"); signingCertificate = by })
			usedRevocations = listOf(XmlRevocation().apply { setId("R"); signingCertificate = by })
		}
		return DiagnosticData(data).vouchedForByNonAuthority(setOf("person")) { listed && it.entityKey == "person" }
	}

	test("what a certificate below the person signed rests on the person, and nothing else does") {
		val person = chained("person", trusted = true)
		val authority = chained("authority", trusted = true)
		val between = chained("between")

		restingOnPerson(chained("signer", person)) shouldBe setOf("S", "T", "R")
		restingOnPerson(chained("signer", between, person, authority)) shouldBe setOf("S", "T", "R")
		restingOnPerson(chained("person", authority, trusted = true)) shouldBe emptySet()
		restingOnPerson(chained("signer", authority, person)) shouldBe emptySet()
		restingOnPerson(chained("signer", trusted = true, issuers = arrayOf(person))) shouldBe emptySet()
		restingOnPerson(chained("signer", chained("person"))) shouldBe emptySet()
		restingOnPerson(chained("signer")) shouldBe emptySet()
		restingOnPerson(null) shouldBe emptySet()
	}

	test("looking through very many tokens ends an operation whose time is used up") {
		val data = XmlDiagnosticData().apply {
			usedRevocations = List(256) { XmlRevocation().apply { setId("R$it") } }
		}

		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run {
				DiagnosticData(data).vouchedForByNonAuthority(emptySet()) { false }
			}
		}
	}

	test("what a trusted list vouches for does not rest on the person") {
		restingOnPerson(chained("signer", chained("person", trusted = true)), listed = true) shouldBe emptySet()
	}
})
