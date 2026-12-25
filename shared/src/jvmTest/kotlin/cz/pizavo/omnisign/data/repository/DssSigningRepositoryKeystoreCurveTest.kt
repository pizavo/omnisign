package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.DssTokenService
import cz.pizavo.omnisign.data.service.Pkcs11Discoverer
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Verifies that an elliptic curve key of a keystore file, PKCS#12 or JKS, signs a document whatever its curve is:
 * on the NIST curves, and on the Brainpool curves and secp256k1, on which the JDK reads a key but does not sign.
 *
 * The files are opened by a real [DssTokenService], and each signature is checked against the key it was made with.
 */
class DssSigningRepositoryKeystoreCurveTest : FunSpec({

	val dir = tempdir()
	val password = "test1234"
	val bouncyCastle = BouncyCastleProvider()

	/** A keystore file of [type] with a key on [curve] and a self-signed certificate for it. */
	fun keystore(type: String, curve: String): File {
		val keyPair = KeyPairGenerator.getInstance("EC", bouncyCastle)
			.apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()
		val subject = X500Name("CN=OmniSign Curve $curve")
		val now = Clock.System.now()
		val holder = JcaX509v3CertificateBuilder(
			subject,
			BigInteger.ONE,
			Date(now.minus(1.days).toEpochMilliseconds()),
			Date(now.plus(365.days).toEpochMilliseconds()),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(bouncyCastle).build(keyPair.private))
		val certificate = JcaX509CertificateConverter().setProvider(bouncyCastle).getCertificate(holder)
		val store = KeyStore.getInstance(type).apply {
			load(null, null)
			setKeyEntry("signer", keyPair.private, password.toCharArray(), arrayOf(certificate))
		}
		return File(dir, "$curve.$type").also { file ->
			file.outputStream().use { store.store(it, password.toCharArray()) }
		}
	}

	val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
	every { dssServiceFactory.buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
	every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(CommonCertificateVerifier())
	}
	val discoverer = mockk<Pkcs11Discoverer>()
	every { discoverer.discoveryRunning } returns MutableStateFlow(false)
	every { discoverer.getCachedTokens() } returns emptyList()
	val repository = DssSigningRepository(
		DssTokenService(mockk(), pkcs11Discoverer = discoverer), mockk(), mockk(relaxed = true),
		dssServiceFactory, AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), Pkcs11SessionCache(),
		SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		Pkcs11TokenLocks(), signingKeyCheckerAt(),
	)

	val config = ResolvedConfig.resolve(
		GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B),
		profile = null,
		operationOverrides = null,
	).shouldBeRight()

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/**
	 * Sign a PDF with the key in [file], digested with [hash] and with [encryption] when one is given, and read the
	 * algorithm back out of the signature, once its value has been checked against the certificate of the key.
	 */
	suspend fun algorithmSignedWith(
		file: File,
		hash: HashAlgorithm = HashAlgorithm.SHA256,
		encryption: EncryptionAlgorithm? = null,
	): SignatureAlgorithm {
		val result = repository.signDocument(
			SigningParameters(
				inputBytes = plainPdf(),
				inputName = "input.pdf",
				keystoreFile = file.absolutePath,
				keystorePassword = password.sensitive(),
				hashAlgorithm = hash,
				encryptionAlgorithm = encryption,
				addTimestamp = false,
				resolvedConfig = config,
			),
		).shouldBeRight()
		val signature = PDFDocumentValidator(InMemoryDocument(result.outputBytes))
			.apply { setCertificateVerifier(CommonCertificateVerifier()) }
			.signatures
			.single()
		signature.signatureCryptographicVerification.isSignatureValid.shouldBeTrue()
		return signature.signatureAlgorithm
	}

	listOf("PKCS12", "JKS").forEach { type ->
		listOf(
			"brainpoolP256r1", "brainpoolP384r1", "brainpoolP512r1", "secp256k1", "secp256r1", "secp384r1", "secp521r1",
		).forEach { curve ->
			test("a key on $curve in a $type file signs") {
				algorithmSignedWith(keystore(type, curve)) shouldBe SignatureAlgorithm.ECDSA_SHA256
			}
		}
	}

	test("a key on a Brainpool curve signs with the hash and the kind of ECDSA that are chosen") {
		val file = keystore("PKCS12", "brainpoolP384r1")

		algorithmSignedWith(file, HashAlgorithm.SHA384) shouldBe SignatureAlgorithm.ECDSA_SHA384
		algorithmSignedWith(file, HashAlgorithm.SHA3_512) shouldBe SignatureAlgorithm.ECDSA_SHA3_512
		algorithmSignedWith(file, HashAlgorithm.SHA256, EncryptionAlgorithm.PLAIN_ECDSA) shouldBe
			SignatureAlgorithm.PLAIN_ECDSA_SHA256
	}
})
