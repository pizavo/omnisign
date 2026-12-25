package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jcajce.provider.asymmetric.x509.CertificateFactory
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.InvalidKeyException
import java.security.KeyPairGenerator
import java.security.SignatureException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * Verifies that a [WorkCheckingCertificate] says the same as the certificate it stands for, and that asking it for a
 * name ends an operation whose time is used up.
 */
class WorkCheckingCertificateTest : FunSpec({

	val now = Clock.System.now()

	/** The date that lies [days] days after today. */
	fun inDays(days: Int): Date = Date.from((now + days.days).toJavaInstant())

	val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
	val names = GeneralNames(GeneralName(GeneralName.dNSName, "example.org"))
	val known = JcaX509v3CertificateBuilder(
		X500Name("CN=issuer"), BigInteger.TEN, inDays(-3), inDays(-2), X500Name("CN=holder"), keys.public,
	).build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private)).encoded
	val encoded = JcaX509v3CertificateBuilder(
		X500Name("CN=issuer"), BigInteger.TEN, inDays(-1), inDays(1), X500Name("CN=holder"), keys.public,
	).apply {
		setSubjectUniqueID(booleanArrayOf(true, false, true))
		setIssuerUniqueID(booleanArrayOf(true, true, false))
		addExtension(Extension.basicConstraints, true, BasicConstraints(3))
		addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign))
		addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_OCSPSigning))
		addExtension(Extension.subjectAlternativeName, false, names)
		addExtension(Extension.issuerAlternativeName, false, names)
		addExtension(ASN1ObjectIdentifier("1.3.6.1.4.1.99999.3"), true, DERNull.INSTANCE)
	}.build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private)).encoded

	/** A certificate as BouncyCastle reads it from [bytes]. */
	fun read(bytes: ByteArray) =
		CertificateFactory().engineGenerateCertificate(bytes.inputStream()) as X509Certificate

	val plain = read(encoded)
	val checking = WorkCheckingCertificate(plain)

	/** [value] in a form that two of it can be compared in. */
	fun comparable(value: Any?): Any? = when (value) {
		is ByteArray -> value.toList()
		is BooleanArray -> value.toList()
		else -> value
	}

	test("it answers every question as the certificate it stands for") {
		val questions = X509Certificate::class.java.methods
			.filter { it.parameterCount == 0 && it.declaringClass != Any::class.java }

		questions.map { it.name }.toSet().size shouldBe questions.size
		questions.filter { it.returnType != Void.TYPE }.forEach {
			withClue(it.name) {
				comparable(it.invoke(checking)) shouldNotBe null
				comparable(it.invoke(checking)) shouldBe comparable(it.invoke(plain))
			}
		}
		comparable(checking.getExtensionValue(Extension.keyUsage.id)) shouldNotBe null
		comparable(checking.getExtensionValue(Extension.keyUsage.id)) shouldBe
			comparable(plain.getExtensionValue(Extension.keyUsage.id))
		checking.toString() shouldBe plain.toString()
		checking.hasUnsupportedCriticalExtension() shouldBe true
		WorkCheckingCertificate(read(known)).hasUnsupportedCriticalExtension() shouldBe false
	}

	test("it is valid when the certificate is") {
		shouldNotThrowAny { checking.checkValidity() }
		shouldNotThrowAny { checking.checkValidity(inDays(0)) }
		shouldThrow<CertificateExpiredException> { checking.checkValidity(inDays(2)) }
		shouldThrow<CertificateNotYetValidException> { checking.checkValidity(inDays(-2)) }
		shouldThrow<CertificateExpiredException> { WorkCheckingCertificate(read(known)).checkValidity() }
	}

	test("it knows who signed it") {
		val others = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
		val provider = installLimitedProvider()

		shouldNotThrowAny {
			checking.verify(keys.public)
			checking.verify(keys.public, provider.name)
			checking.verify(keys.public, provider)
		}
		listOf<() -> Unit>(
			{ checking.verify(others) },
			{ checking.verify(others, provider.name) },
			{ checking.verify(others, provider) },
		).forEach { verify ->
			val refusal = runCatching(verify).exceptionOrNull()
			(refusal is SignatureException || refusal is InvalidKeyException) shouldBe true
		}
	}

	test("it equals every certificate with its encoding, and no other") {
		val another = read(CostlyDocuments().trustAnchor)

		(checking == WorkCheckingCertificate(read(encoded))) shouldBe true
		(checking == plain) shouldBe true
		(plain == checking) shouldBe true
		checking.hashCode() shouldBe plain.hashCode()
		(checking == another) shouldBe false
		(another == checking) shouldBe false
	}

	test("asking for a name ends an operation whose time is used up, and asking for anything else does not") {
		/** What [question] ends with when the time of the operation that asks it is used up. */
		fun refusal(question: (X509Certificate) -> Unit): Throwable? = runCatching {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { question(checking) }
		}.exceptionOrNull()

		(refusal { it.issuerX500Principal } is DocumentTooCostlyError) shouldBe true
		(refusal { it.subjectX500Principal } is DocumentTooCostlyError) shouldBe true
		refusal { it.serialNumber } shouldBe null
		refusal { it.encoded } shouldBe null
	}
})
