package cz.pizavo.omnisign.data.repository

import arrow.core.left
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.denyReading
import cz.pizavo.omnisign.data.file.isReadableDataFile
import cz.pizavo.omnisign.data.file.withSocketFile
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.trust.certFingerprint
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.enums.toDss
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.ReadableTrust
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.trust.UnreadableTrustedCertificate
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.alert.status.ObjectStatus
import eu.europa.esig.dss.detailedreport.jaxb.XmlConclusion
import eu.europa.esig.dss.detailedreport.jaxb.XmlMessage
import eu.europa.esig.dss.detailedreport.jaxb.XmlTimestamp
import eu.europa.esig.dss.detailedreport.jaxb.XmlValidationTimestampQualification
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm as DssEncryptionAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel
import eu.europa.esig.dss.enumerations.TimestampQualification
import eu.europa.esig.dss.i18n.MessageTag
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.simplereport.jaxb.XmlSignature
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.KeyStoreCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import eu.europa.esig.dss.validation.reports.Reports
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TimeStampRequestGenerator
import org.bouncycastle.tsp.TimeStampTokenGenerator
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Locale
import java.util.Properties
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.time.Duration

/**
 * Verifies the critical invariants of [DssServiceFactory] and [DssValidationRepository]
 * that protect against two past regressions:
 *
 * 1. **OJ keystore missing** — the bundled `lotl-keystore.p12` classpath resource must be
 *    present, parseable as PKCS12, and contain at least one EU signing certificate.
 *
 * 2. **Ephemeral TL cache** — the TL cache directory must be a persistent, user-specific
 *    location (not the system temp directory) and the online-loader expiration must be
 *    strictly positive so DSS can reuse cached responses between validation calls.
 *
 * It also checks the result for a document without signatures, that one which is not a PDF, or is a
 * PDF that cannot be read, fails with [ValidationError.InvalidDocument] while a fault of the machine
 * does not, and that a signed document's report reads in the language it is asked for, or in
 * English for a language without a translation, even on a machine whose default locale is Czech.
 * A signed document's report also names the signing certificate's SHA-256 fingerprint.
 *
 * A custom policy file is the policy a document is validated under, and a custom policy without a
 * usable file fails validation with [ValidationError.InvalidPolicy] instead of falling back to the
 * default policy. A placeholder of cloud storage is usable, and no special file is.
 *
 * Signed and timestamped documents are validated against the anchors a [FileTrustStore] holds, as the
 * apps validate them, with the test CA's revocation list at hand: a signature or timestamp the store
 * anchors passes, one over a document changed afterwards fails, one without an anchor is
 * indeterminate, and a signature anchored at a CA the store trusts for timestamps only keeps the
 * document from being valid.
 *
 * A date DSS does not give, such as the validity of a signing certificate the signature does not carry,
 * is unknown in the report rather than a made-up date.
 *
 * A signature made with a disabled hash or encryption algorithm says so in a warning, whichever algorithm
 * it is and whatever policy the document is validated under.
 *
 * A verifier's warning about certificates or timestamps of the document counts and dates, on each signature and
 * timestamp, one inside a signature included, that one's own alone, and in the notices what belongs to none.
 *
 * A certificate the trust store anchors names each scope of the store that holds it. A trust store that
 * cannot be read, or gives only a part of what it holds, vouches for nothing, and the report says so once,
 * in its notices.
 *
 * A timestamp's qualification is the short name DSS gives it, and missing when DSS could not tell. The reasons DSS
 * gives for it are the timestamp's, each once, whether it stands inside a signature or beside one.
 *
 * A raw report DSS cannot write is missing from the report, which keeps its verdict, and logged.
 */
class DssValidationRepositoryTest : FunSpec({

	val repository = DssValidationRepository(
		DssServiceFactory(mockk(relaxed = true)),
		FileTrustStore(tempdir().toPath()),
		DssWarningSanitizer(),
		DocumentInputErrorDetector(),
	)
	val tmpDir = tempdir()

	fun tmpFile(name: String): File = File(tmpDir, name).also { it.createNewFile() }

	test("OJ keystore resource exists on the classpath") {
		val stream = DssServiceFactory::class.java
			.getResourceAsStream(DssServiceFactory.OJ_KEYSTORE_RESOURCE)
		stream shouldNotBe null
		stream!!.close()
	}

	test("OJ keystore is a valid PKCS12 openable with the expected password") {
		val stream = DssServiceFactory::class.java
			.getResourceAsStream(DssServiceFactory.OJ_KEYSTORE_RESOURCE)!!
		val source = KeyStoreCertificateSource(
			stream,
			DssServiceFactory.OJ_KEYSTORE_TYPE,
			DssServiceFactory.OJ_KEYSTORE_PASSWORD.toCharArray(),
		)
		source.certificates.shouldNotBeEmpty()
	}

	test("TL cache expiration is strictly positive (not zero or negative)") {
		DssServiceFactory.TL_CACHE_EXPIRATION_MS shouldBeGreaterThan 0L
	}

	test("TL cache expiration is at least one hour") {
		val oneHourMs = 60 * 60 * 1000L
		DssServiceFactory.TL_CACHE_EXPIRATION_MS shouldBeGreaterThan oneHourMs
	}

	test("tlCacheDir is not the system temporary directory") {
		val cacheDir = DssServiceFactory.tlCacheDir()
		val sysTmp = System.getProperty("java.io.tmpdir")
		cacheDir.absolutePath shouldNotContain sysTmp
	}

	test("tlCacheDir path contains the omnisign application subdirectory") {
		val cacheDir = DssServiceFactory.tlCacheDir()
		cacheDir.absolutePath shouldContain "omnisign"
	}

	test("tlCacheDir path ends with the tl-cache subdirectory") {
		val cacheDir = DssServiceFactory.tlCacheDir()
		cacheDir.name shouldBe "tl-cache"
	}

	test("tlCacheDir is rooted inside the platform user-data directory") {
		val cacheDir = DssServiceFactory.tlCacheDir()
		val userHome = System.getProperty("user.home")
		val os = System.getProperty("os.name", "").lowercase()

		val expectedRoots = when {
			os.contains("win") -> listOf(
				System.getenv("LOCALAPPDATA") ?: "$userHome/AppData/Local",
			)
			os.contains("mac") -> listOf("$userHome/Library/Caches")
			else -> listOf(
				System.getenv("XDG_CACHE_HOME") ?: "$userHome/.cache",
			)
		}.map { File(it).canonicalPath }

		val cacheDirCanonical = cacheDir.canonicalPath
		val isUnderExpectedRoot = expectedRoots.any { cacheDirCanonical.startsWith(it) }
		isUnderExpectedRoot shouldBe true
	}

	fun repositoryOver(factory: DssServiceFactory) = DssValidationRepository(
		factory, FileTrustStore(tempdir().toPath()), DssWarningSanitizer(), DocumentInputErrorDetector(),
	)

	fun unsignedPdf(name: String): File = tmpFile(name).also { file ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(file)
		}
	}

	/** An unsigned PDF, encrypted so that [userPassword] opens it for reading, or anyone when it is blank. */
	fun encryptedPdf(name: String, userPassword: String): File = tmpFile(name).also { file ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.protect(StandardProtectionPolicy("owner", userPassword, AccessPermission()))
			document.save(file)
		}
	}

	test("validateDocument returns InvalidDocument, with the reason, for a document that is not a PDF") {
		mapOf(
			"text.pdf" to "this is not a PDF".encodeToByteArray(),
			"empty.pdf" to ByteArray(0),
			"word.pdf" to byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64),
			"page.pdf" to "<!DOCTYPE html><html><body>404 Not Found<br></body></html>".encodeToByteArray(),
			"keystore.pdf" to DssValidationRepositoryTest::class.java.getResourceAsStream("/e2e/signer.test.p12")
				.shouldNotBeNull().readBytes(),
			"late-header.pdf" to "junk\n".encodeToByteArray() + unsignedPdf("late-header-source.pdf").readBytes(),
			"signature.p7m" to CostlyDocuments().signatureFile(timestamps = 1),
		).forEach { (name, bytes) ->
			withClue(name) {
				val error = repository.validateDocument(ValidationParameters(inputBytes = bytes, inputName = name))
					.shouldBeLeft().shouldBeInstanceOf<ValidationError.InvalidDocument>()

				error.text shouldBe LocalizableText.of(MessageKey.VALIDATION_INVALID_DOCUMENT)
				error.details shouldBe error.cause.shouldNotBeNull().message
				error.details.shouldNotBeNull().shouldNotBeBlank()
			}
		}
	}

	test("validateDocument returns InvalidDocument for a PDF that is damaged or needs a password") {
		val sound = unsignedPdf("sound.pdf").readBytes()
		mapOf(
			"header.pdf" to "%PDF-1.7\n".encodeToByteArray(),
			"truncated.pdf" to sound.copyOf(sound.size / 3),
			"locked.pdf" to encryptedPdf("locked.pdf", userPassword = "secret").readBytes(),
		).forEach { (name, bytes) ->
			withClue(name) {
				repository.validateDocument(ValidationParameters(inputBytes = bytes, inputName = name))
					.shouldBeLeft().shouldBeInstanceOf<ValidationError.InvalidDocument>()
			}
		}
	}

	test("validateDocument validates an encrypted PDF that opens without a password") {
		val restricted = encryptedPdf("restricted.pdf", userPassword = "")

		repository.validateDocument(
			ValidationParameters(inputBytes = restricted.readBytes(), inputName = restricted.name)
		).shouldBeRight().overallResult shouldBe ValidationResult.NO_SIGNATURES
	}

	test("validateDocument returns ValidationFailed for a sound PDF when the machine is at fault") {
		val sound = unsignedPdf("sound-on-a-faulty-machine.pdf").readBytes()
		listOf(
			DSSException("Unable to read the PDF", IOException("No space left on device")),
			UnsupportedOperationException("Document format not recognized/handled"),
			IllegalStateException("no PDF object factory"),
		).forEach { fault ->
			val factory = mockk<DssServiceFactory>(relaxed = true) {
				every { buildPdfObjectFactory() } throws fault
				every { buildValidationCertificateVerifier(any(), any(), any()) } returns
					CertificateVerifierResult(CommonCertificateVerifier(true))
			}

			repositoryOver(factory).validateDocument(ValidationParameters(inputBytes = sound, inputName = "sound.pdf"))
				.shouldBeLeft() shouldBe ValidationError.validationFailed(fault.message, fault)
		}
	}

	test("validateDocument returns a JVM error as ValidationFailed, whose details name the error") {
		val missingClass = NoClassDefFoundError("jdk/net/Sockets")
		val factory = mockk<DssServiceFactory> {
			every { buildValidationCertificateVerifier(any(), any(), any()) } throws missingClass
		}

		repositoryOver(factory)
			.validateDocument(ValidationParameters(inputBytes = ByteArray(0), inputName = "unlinked.pdf"))
			.shouldBeLeft() shouldBe
			ValidationError.validationFailed("java.lang.NoClassDefFoundError: jdk/net/Sockets", missingClass)
	}

	test("validateDocument reports NO_SIGNATURES, not VALID, for a PDF without signatures") {
		val unsigned = unsignedPdf("unsigned.pdf")

		val report = repository.validateDocument(
			ValidationParameters(
				inputBytes = unsigned.readBytes(),
				inputName = unsigned.name,
			)
		).shouldBeRight()

		report.signatures.shouldBeEmpty()
		report.overallResult shouldBe ValidationResult.NO_SIGNATURES
	}

	test("validateDocument reports NO_SIGNATURES for a PDF without signatures when revocation is checked") {
		val unsigned = unsignedPdf("unsigned-revocation-checked.pdf")
		val config = ResolvedConfig(
			hashAlgorithm = HashAlgorithm.SHA256,
			encryptionAlgorithm = null,
			signatureLevel = SignatureLevel.PADES_BASELINE_B,
			timestampServer = null,
			ocsp = OcspConfig(),
			crl = CrlConfig(),
			validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
		)

		repository.validateDocument(
			ValidationParameters(
				inputBytes = unsigned.readBytes(),
				inputName = unsigned.name,
				resolvedConfig = config,
			)
		).shouldBeRight().overallResult shouldBe ValidationResult.NO_SIGNATURES
	}

	/** A PDF signed with the committed test signer's RSA key, padded as [encryption] says. */
	fun signedPdf(
		encryption: DssEncryptionAlgorithm = DssEncryptionAlgorithm.RSA,
		timestamps: TSPSource? = null,
	): ByteArray {
		val p12 = DssValidationRepositoryTest::class.java.getResourceAsStream("/e2e/signer.test.p12")?.readBytes()
			?: error("Missing test fixture /e2e/signer.test.p12")
		return Pkcs12SignatureToken(p12, KeyStore.PasswordProtection("test1234".toCharArray())).use { token ->
			val key = token.keys.first()
			val parameters = PAdESSignatureParameters().apply {
				signatureLevel =
					if (timestamps == null) DssSignatureLevel.PAdES_BASELINE_B else DssSignatureLevel.PAdES_BASELINE_T
				contentSize = 2 * contentSize
				signingCertificate = key.certificate
				certificateChain = key.certificateChain.toList()
				encryptionAlgorithm = encryption
			}
			val service = PAdESService(CommonCertificateVerifier(true)).apply {
				setPdfObjFactory(PdfBoxNativeObjectFactory())
				timestamps?.let(::setTspSource)
			}
			val document = InMemoryDocument(unsignedPdf("to-sign.pdf").readBytes())
			val signature = token.sign(service.getDataToSign(document, parameters), parameters.signatureAlgorithm, key)
			service.signDocument(document, parameters, signature).openStream().use { it.readBytes() }
		}
	}

	fun dssMessage(resource: String, key: String): String = Properties().apply {
		val stream = DssValidationRepositoryTest::class.java.getResourceAsStream(resource)
			?: error("resource not found on the classpath: $resource")
		stream.reader(Charsets.UTF_8).use { load(it) }
	}.getProperty(key)

	/**
	 * A verifier with no trust anchors and no online sources, whose alerts are silenced as
	 * [DssServiceFactory.buildValidationCertificateVerifier] silences them when revocation is not
	 * checked, so that the report, rather than an exception, tells of the untrusted chain.
	 */
	fun offlineVerifier(): CommonCertificateVerifier = CommonCertificateVerifier(true).apply {
		alertOnMissingRevocationData = null
		alertOnInvalidTimestamp = null
		alertOnRevokedCertificate = null
		alertOnExpiredCertificate = null
		alertOnNotYetValidCertificate = null
		alertOnUncoveredPOE = null
		alertOnNoRevocationAfterBestSignatureTime = null
	}

	val offlineRepository = DssValidationRepository(
		mockk<DssServiceFactory>(relaxed = true).also { factory ->
			every { factory.buildPdfObjectFactory() } returns PdfBoxNativeObjectFactory()
			every { factory.buildValidationCertificateVerifier(any(), any(), any()) } answers {
				CertificateVerifierResult(offlineVerifier())
			}
		},
		FileTrustStore(tempdir().toPath()),
		DssWarningSanitizer(),
		DocumentInputErrorDetector(),
	)

	test("on a Czech machine a report asked for in English or German reads in English, and one asked for in Czech in Czech") {
		val signed = signedPdf()
		val untrustedChain = MessageTag.BBB_XCV_CCCBB_SIG_ANS.id
		val english = LocalizableText.Literal(dssMessage("/dss-messages.properties", untrustedChain))
		val czech = LocalizableText.Literal(dssMessage("/dss-messages_cs.properties", untrustedChain))

		suspend fun errorsIn(language: String?): List<LocalizableText> =
			offlineRepository.validateDocument(
				ValidationParameters(inputBytes = signed, inputName = "signed.pdf", language = language)
			).shouldBeRight().signatures.single().errors

		val default = Locale.getDefault()
		val display = Locale.getDefault(Locale.Category.DISPLAY)
		val format = Locale.getDefault(Locale.Category.FORMAT)
		Locale.setDefault(Locale.forLanguageTag("cs-CZ"))
		try {
			errorsIn("en") shouldContain english
			errorsIn("de") shouldContain english
			errorsIn("cs") shouldContain czech
			errorsIn(null) shouldContain czech
		} finally {
			Locale.setDefault(default)
			Locale.setDefault(Locale.Category.DISPLAY, display)
			Locale.setDefault(Locale.Category.FORMAT, format)
		}
	}

	test("a signature's summary names its signing certificate's SHA-256 fingerprint, the one the full-certificate view shows") {
		val p12 = DssValidationRepositoryTest::class.java.getResourceAsStream("/e2e/signer.test.p12")?.readBytes()
			?: error("Missing test fixture /e2e/signer.test.p12")
		val signerDer = Pkcs12SignatureToken(p12, KeyStore.PasswordProtection("test1234".toCharArray())).use { token ->
			token.keys.first().certificate.encoded
		}
		val expected = MessageDigest.getInstance("SHA-256").digest(signerDer).joinToString(":") { "%02X".format(it) }

		val certificate = offlineRepository.validateDocument(
			ValidationParameters(inputBytes = signedPdf(), inputName = "signed.pdf")
		).shouldBeRight().signatures.single().certificate

		certificate.sha256Fingerprint shouldBe expected
		certificate.chain.first().details.first { it.title == "Fingerprints" }.fields
			.single { it.label == "SHA-256" }.value shouldBe expected
	}

	/** The name DSS's default validation policy gives itself. */
	val defaultPolicyName = "QES AES/QC AES TL based"

	/** DSS's default validation policy renamed [name], written to a file of its own in [tmpDir]. */
	fun renamedDefaultPolicy(name: String): File {
		val xml = DssValidationRepositoryTest::class.java.getResource("/policy/constraint.xml")?.readText()
			?: error("DSS's default validation policy is not on the classpath")
		val renamed = xml.replaceFirst("Name=\"$defaultPolicyName\"", "Name=\"$name\"")
		check(renamed != xml) { "DSS's default validation policy is not named $defaultPolicyName" }
		return File(tmpDir, "${name.replace(' ', '-')}.xml").also { it.writeText(renamed) }
	}

	/** An offline configuration that validates under [policyType], with [customPolicyPath] as its policy file. */
	fun policyConfig(policyType: ValidationPolicyType, customPolicyPath: String?): ResolvedConfig = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(),
		crl = CrlConfig(),
		validation = ValidationConfig(
			policyType = policyType,
			customPolicyPath = customPolicyPath,
			checkRevocation = false,
			useEuLotl = false,
		),
	)

	/** Validate a signed document under [config] and [customPolicyPath], asking for its simple report. */
	suspend fun validateSigned(config: ResolvedConfig?, customPolicyPath: String? = null) =
		offlineRepository.validateDocument(
			ValidationParameters(
				inputBytes = signedPdf(),
				inputName = "signed.pdf",
				customPolicyPath = customPolicyPath,
				resolvedConfig = config,
				rawReportFormats = setOf(RawReportFormat.XML_SIMPLE),
			)
		)

	/** The name of the policy [report]'s simple report says the document was validated under. */
	fun policyNameOf(report: ValidationReport): String {
		val xml = report.rawReports.getValue(RawReportFormat.XML_SIMPLE)
		return Regex("<(?:\\w+:)?PolicyName>([^<]*)</(?:\\w+:)?PolicyName>").find(xml)?.groupValues?.get(1)
			?: error("the simple report names no validation policy")
	}

	/** The error validating a signed document under [config] and [customPolicyPath] fails with. */
	suspend fun policyErrorOf(config: ResolvedConfig?, customPolicyPath: String? = null): ValidationError.InvalidPolicy =
		validateSigned(config, customPolicyPath).shouldBeLeft().shouldBeInstanceOf<ValidationError.InvalidPolicy>()

	test("a configured custom policy file is the policy a document is validated under") {
		val custom = renamedDefaultPolicy("Configured custom policy")

		policyNameOf(validateSigned(null).shouldBeRight()) shouldBe defaultPolicyName
		policyNameOf(validateSigned(policyConfig(ValidationPolicyType.CUSTOM_FILE, custom.path)).shouldBeRight()) shouldBe
			"Configured custom policy"
	}

	test("a policy file given for the operation is used whatever policy the configuration names") {
		val operation = renamedDefaultPolicy("Operation policy")
		val missing = File(tmpDir, "missing-configured-policy.xml").path

		for (config in listOf(
			policyConfig(ValidationPolicyType.CUSTOM_FILE, missing),
			policyConfig(ValidationPolicyType.DEFAULT_ETSI, null),
			null,
		)) {
			policyNameOf(validateSigned(config, operation.path).shouldBeRight()) shouldBe "Operation policy"
		}
	}

	test("the default policy ignores a configured custom policy file, even one that does not exist") {
		val missing = File(tmpDir, "unused-policy.xml").path

		policyNameOf(validateSigned(policyConfig(ValidationPolicyType.DEFAULT_ETSI, missing)).shouldBeRight()) shouldBe
			defaultPolicyName
	}

	test("a custom policy without a policy file fails validation instead of falling back to the default policy") {
		val notSet = LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_NOT_SET)

		policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, null)).text shouldBe notSet
		policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, "  ")).text shouldBe notSet
		policyErrorOf(null, customPolicyPath = "").text shouldBe notSet
	}

	test("a policy file that does not exist, a folder, or a path no file can have fails validation, naming the path") {
		val missing = File(tmpDir, "missing-policy.xml").path
		val impossible = "policy\u0000.xml"

		policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, missing)).text shouldBe
			LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, missing)
		policyErrorOf(null, customPolicyPath = missing).text shouldBe
			LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, missing)
		policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, tmpDir.path)).text shouldBe
			LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, tmpDir.path)
		policyErrorOf(null, customPolicyPath = impossible).text shouldBe
			LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, impossible)
	}

	test("a special file named as the policy file fails validation, naming the path") {
		withSocketFile("policy.xml") { socket ->
			val unreadable = LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, socket.toString())

			policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, socket.toString())).text shouldBe unreadable
			policyErrorOf(null, customPolicyPath = socket.toString()).text shouldBe unreadable
		}
	}

	test("a policy file Java counts as no regular file, such as a cloud placeholder, is opened all the same") {
		withSocketFile("policy.xml") { placeholder ->
			mockkStatic(Path::isReadableDataFile)
			every { placeholder.isReadableDataFile(any()) } returns true

			val error = try {
				policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, placeholder.toString()))
			} finally {
				unmockkStatic(Path::isReadableDataFile)
			}

			error.text shouldBe LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_INVALID, placeholder.toString())
			error.details.shouldNotBeNull() shouldContain "$placeholder ("
		}
	}

	test("a policy file this user may not read fails validation, naming the path, though it holds a policy").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val policy = renamedDefaultPolicy("Unreadable policy")
		val config = policyConfig(ValidationPolicyType.CUSTOM_FILE, policy.path)
		val restore = denyReading(policy.toPath())

		val error = try {
			policyErrorOf(config)
		} finally {
			restore()
		}

		error.text shouldBe LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, policy.path)
		policyNameOf(validateSigned(config).shouldBeRight()) shouldBe "Unreadable policy"
	}

	test("a policy file that holds no validation policy fails validation, naming the path and the reason") {
		val empty = File(tmpDir, "empty-policy.xml").also { it.writeText("") }
		val other = File(tmpDir, "other-policy.xml").also { it.writeText("<NotAPolicy/>") }

		for (file in listOf(empty, other)) {
			val error = policyErrorOf(policyConfig(ValidationPolicyType.CUSTOM_FILE, file.path))
			error.text shouldBe LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_INVALID, file.path)
			error.details.shouldNotBeNull().shouldNotBeBlank()
		}
	}

	/** The password of every committed end-to-end key store. */
	val fixturePassword = "test1234".toCharArray()

	/** The committed end-to-end PKCS#12 key store [name], loaded. */
	fun fixtureKeyStore(name: String): KeyStore = KeyStore.getInstance("PKCS12").apply {
		val stream = DssValidationRepositoryTest::class.java.getResourceAsStream("/e2e/$name")
			?: error("Missing test fixture /e2e/$name")
		stream.use { load(it, fixturePassword) }
	}

	val caKeyStore = fixtureKeyStore("ca.test.p12")
	val caAlias: String = caKeyStore.aliases().nextElement()
	val caCert = caKeyStore.getCertificate(caAlias) as X509Certificate

	/** The test CA's revocation list, which revokes nothing and is current while the spec runs. */
	val caCrl: ByteArray = TestPki(caCert, caKeyStore.getKey(caAlias, fixturePassword) as PrivateKey).buildCrl(
		thisUpdate = Date(System.currentTimeMillis() - 86_400_000L),
		nextUpdate = Date(System.currentTimeMillis() + 3650 * 86_400_000L),
	).encoded

	val tsaKeyStore = fixtureKeyStore("tsa.test.p12")
	val tsaAlias: String = tsaKeyStore.aliases().nextElement()

	/**
	 * Stamps with the committed test TSA's key in this process, as a timestamp server would answer DSS, so
	 * that no test needs a network.
	 */
	val offlineTsp = TSPSource { digestAlgorithm, digest ->
		val chain = tsaKeyStore.getCertificateChain(tsaAlias).map { it as X509Certificate }
		val key = tsaKeyStore.getKey(tsaAlias, fixturePassword) as PrivateKey
		val sha256 = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)
		val generator = TimeStampTokenGenerator(
			JcaSimpleSignerInfoGeneratorBuilder().build("SHA256withRSA", key, chain.first()),
			JcaDigestCalculatorProviderBuilder().build().get(sha256),
			ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"),
		).apply { addCertificates(JcaCertStore(chain)) }
		val request = TimeStampRequestGenerator().apply { setCertReq(true) }
			.generate(ASN1ObjectIdentifier(digestAlgorithm.oid), digest)
		TimestampBinary(generator.generate(request, BigInteger.ONE, Date()).encoded)
	}

	/** [pdf], unsigned unless given, with a document timestamp from [offlineTsp] over it. */
	fun timestampedPdf(pdf: ByteArray = unsignedPdf("to-timestamp.pdf").readBytes()): ByteArray {
		val service = PAdESService(CommonCertificateVerifier(true)).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			setTspSource(offlineTsp)
		}
		return service.timestamp(InMemoryDocument(pdf), PAdESTimestampParameters()).openStream().use { it.readBytes() }
	}

	/** [pdf] with the version digit of its `%PDF-1.x` header changed, a byte every signature and timestamp covers. */
	fun tampered(pdf: ByteArray): ByteArray {
		String(pdf, 0, 7, Charsets.US_ASCII) shouldBe "%PDF-1."
		return pdf.copyOf().also { it[7] = if (it[7] == '7'.code.toByte()) '6'.code.toByte() else '7'.code.toByte() }
	}

	/** A trust store holding each of [anchors]' certificates in the global scope, trusted for its role. */
	suspend fun storeWith(vararg anchors: Pair<X509Certificate, TrustedCertificateType>): FileTrustStore =
		FileTrustStore(tempdir().toPath()).also { store ->
			anchors.forEach { (cert, type) -> store.add(TrustScope.Global, cert.encoded, type).shouldBeRight() }
		}

	/**
	 * A repository whose verifier trusts the anchors [store] resolves, built from them as the production
	 * factory builds them, and reads the test CA's revocation list offline, so that the revocation status of
	 * a chain the store anchors is settled.
	 */
	fun storeRepository(store: TrustStore): DssValidationRepository {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.buildPdfObjectFactory() } returns PdfBoxNativeObjectFactory()
		every { factory.buildValidationCertificateVerifier(any(), any(), any()) } answers {
			val verifier = offlineVerifier().apply {
				DssServiceFactory.buildTrustedCertSource(secondArg<List<ResolvedTrustAnchor>>())
					?.let { setTrustedCertSources(it) }
				crlSource = ExternalResourcesCRLSource(InMemoryDocument(caCrl))
			}
			CertificateVerifierResult(verifier)
		}
		return DssValidationRepository(factory, store, DssWarningSanitizer(), DocumentInputErrorDetector())
	}

	/**
	 * A repository over [store] whose verifier has no trust anchor, comes with [tlWarnings] and raises
	 * [statuses] through the alert the repository collects its warnings with, as DSS raises them while it
	 * gathers the validation data.
	 */
	fun alertingRepository(
		vararg statuses: ObjectStatus,
		tlWarnings: List<LocalizableText> = emptyList(),
		store: TrustStore = FileTrustStore(tempdir().toPath()),
	): DssValidationRepository {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.buildPdfObjectFactory() } returns PdfBoxNativeObjectFactory()
		every { factory.buildValidationCertificateVerifier(any(), any(), any()) } answers {
			val alert = thirdArg<() -> StatusAlert>()()
			statuses.forEach(alert::alert)
			CertificateVerifierResult(offlineVerifier(), tlWarnings)
		}
		return DssValidationRepository(factory, store, DssWarningSanitizer(), DocumentInputErrorDetector())
	}

	/** DSS's status [message] about the objects of [details], each given with what DSS says of it. */
	fun statusOf(message: String, vararg details: Pair<String, String>): ObjectStatus = ObjectStatus().apply {
		setMessage(message)
		details.forEach { (id, detail) -> addRelatedObjectIdentifierAndErrorMessage(id, detail) }
	}

	/** Validate [pdf] with [repository] and return the report. */
	suspend fun reportOf(repository: DssValidationRepository, pdf: ByteArray): ValidationReport =
		repository.validateDocument(ValidationParameters(inputBytes = pdf, inputName = "document.pdf")).shouldBeRight()

	test("a signature the trust store anchors, by a signer the CA has not revoked, makes the document valid") {
		val report = reportOf(storeRepository(storeWith(caCert to TrustedCertificateType.CA)), signedPdf())

		report.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
		report.overallResult shouldBe ValidationResult.VALID
	}

	test("a signature over a document changed after signing makes it invalid, though the trust store anchors it") {
		val report = reportOf(storeRepository(storeWith(caCert to TrustedCertificateType.CA)), tampered(signedPdf()))

		report.signatures.single().indication shouldBe ValidationIndication.TOTAL_FAILED
		report.overallResult shouldBe ValidationResult.INVALID
	}

	test("a signature no trust anchor vouches for leaves the document indeterminate") {
		val report = reportOf(storeRepository(storeWith()), signedPdf())

		report.signatures.single().indication shouldBe ValidationIndication.INDETERMINATE
		report.overallResult shouldBe ValidationResult.INDETERMINATE
	}

	test("a signature anchored at a CA the trust store trusts for timestamps only leaves the document indeterminate") {
		val report = reportOf(storeRepository(storeWith(caCert to TrustedCertificateType.TSA)), signedPdf())

		val signature = report.signatures.single()
		signature.indication shouldBe ValidationIndication.TOTAL_PASSED
		signature.policyUntrusted.shouldBeTrue()
		report.overallResult shouldBe ValidationResult.INDETERMINATE
	}

	test("an anchored document timestamp passes, fails over a changed document, and is indeterminate unanchored") {
		val anchored = storeRepository(storeWith(caCert to TrustedCertificateType.TSA))
		val timestamped = timestampedPdf()

		reportOf(anchored, timestamped).timestamps.single().indication shouldBe ValidationIndication.TOTAL_PASSED
		reportOf(anchored, tampered(timestamped)).timestamps.single().indication shouldBe
			ValidationIndication.TOTAL_FAILED
		reportOf(storeRepository(storeWith()), timestamped).timestamps.single().indication shouldBe
			ValidationIndication.INDETERMINATE
	}

	/** The DSS identifier of the certificate the key store fixture [name] signs with. */
	fun dssIdOfSignerIn(name: String): String = fixtureKeyStore(name).let { store ->
		CertificateToken(store.getCertificate(store.aliases().nextElement()) as X509Certificate).dssIdAsString
	}

	/** What DSS says of a certificate whose newer revocation data is due on [date]. */
	fun due(date: String) = "No revocation data found after the best signature time [2026-07-09T09:21:41Z]! " +
		"The nextUpdate available after : [${date}T00:00:00Z]"

	/** The report's warning that newer revocation data for [count] is due on [date]. */
	fun staleUntil(count: String, date: String) =
		LocalizableText.of(MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME, count, "${date}T00:00:00Z")

	test("a warning naming certificates of a signature and of the timestamp inside it tells each of its own alone") {
		val report = reportOf(
			alertingRepository(
				statusOf(
					"Revocation data is missing for one or more POE(s).",
					dssIdOfSignerIn("signer.test.p12") to due("2026-07-16"),
					dssIdOfSignerIn("tsa.test.p12") to due("2026-07-23"),
				),
			),
			signedPdf(timestamps = offlineTsp),
		)

		val signature = report.signatures.single()
		signature.warnings.filterIsInstance<LocalizableText.Keyed>() shouldBe
			listOf(staleUntil("1 certificate", "2026-07-16"))
		signature.timestamps.single().warnings.filterIsInstance<LocalizableText.Keyed>() shouldBe
			listOf(staleUntil("1 certificate", "2026-07-23"))
		report.notices.shouldBeEmpty()
		report.tlWarnings.shouldBeEmpty()
	}

	test("a warning naming certificates of a signature, of a timestamp and of neither tells each of its own alone") {
		val pdf = timestampedPdf(signedPdf())
		val report = reportOf(
			alertingRepository(
				statusOf(
					"Revocation data is missing for one or more POE(s).",
					CertificateToken(caCert).dssIdAsString to due("2026-07-20"),
					dssIdOfSignerIn("signer.test.p12") to due("2026-07-16"),
					dssIdOfSignerIn("tsa.test.p12") to due("2026-07-23"),
					"C-FEED0001" to due("2026-08-01"),
				),
			),
			pdf,
		)

		report.signatures.single().warnings.filterIsInstance<LocalizableText.Keyed>() shouldBe
			listOf(staleUntil("2 certificates", "2026-07-20"))
		report.timestamps.single().warnings.filterIsInstance<LocalizableText.Keyed>() shouldBe
			listOf(staleUntil("2 certificates", "2026-07-23"))
		report.notices shouldBe listOf(staleUntil("1 certificate", "2026-08-01"))
		report.tlWarnings.shouldBeEmpty()
	}

	test("a warning naming a timestamp goes to that timestamp, and one naming nothing to the document") {
		val pdf = timestampedPdf(signedPdf())
		val timestampId = reportOf(offlineRepository, pdf).timestamps.single().timestampId

		val report = reportOf(
			alertingRepository(
				statusOf("Broken timestamp(s) detected.", timestampId to "Signature is not intact!"),
				statusOf("Something DSS says of the document as a whole."),
			),
			pdf,
		)

		report.signatures.single().warnings.filterIsInstance<LocalizableText.Keyed>().shouldBeEmpty()
		report.timestamps.single().warnings.filterIsInstance<LocalizableText.Keyed>() shouldBe
			listOf(LocalizableText.of(MessageKey.WARNING_TIMESTAMP_BROKEN, "1 timestamp"))
		report.notices shouldBe listOf(LocalizableText.Literal("Something DSS says of the document as a whole."))
		report.tlWarnings.shouldBeEmpty()
	}

	test("the trusted list warnings hold those of trusted lists alone, and the notices every other of the document") {
		val damagedStore = tempdir().toPath().also { it.resolve("contents.cbor").writeText("damaged") }
		val refreshFailed = LocalizableText.Literal("Could not refresh 1 trusted list (eidas.gov.ie).")
		val config = policyConfig(ValidationPolicyType.DEFAULT_ETSI, null)

		val report = alertingRepository(
			statusOf("Revocation data is missing for one or more POE(s).", "C-FEED0001" to due("2026-08-01")),
			tlWarnings = listOf(refreshFailed),
			store = FileTrustStore(damagedStore),
		).validateDocument(
			ValidationParameters(
				inputBytes = signedPdf(),
				inputName = "signed.pdf",
				resolvedConfig = config.copy(validation = config.validation.copy(useEuLotl = true)),
			),
		).shouldBeRight()

		report.tlWarnings shouldBe
			listOf(LocalizableText.of(MessageKey.VALIDATION_EU_LOTL_UNAVAILABLE), refreshFailed)
		report.notices shouldBe listOf(
			LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE),
			staleUntil("1 certificate", "2026-08-01"),
		)
	}

	test("the validity of a signing certificate the signature does not carry is unknown, not a made-up date") {
		val signature = reportOf(offlineRepository, pdfSignedWithoutCertificate()).signatures.single()

		signature.certificate.chain.shouldBeEmpty()
		signature.certificate.validFrom.shouldBeNull()
		signature.certificate.validTo.shouldBeNull()
		signature.indication shouldNotBe ValidationIndication.TOTAL_PASSED
	}

	/** DSS's own reports on [pdf], validated without a trust anchor or a network. */
	fun dssReports(pdf: ByteArray): Reports = PDFDocumentValidator(InMemoryDocument(pdf)).apply {
		setCertificateVerifier(offlineVerifier())
		setPdfObjFactory(PdfBoxNativeObjectFactory())
	}.validateDocument()

	/** The report the repository makes of [reports]. */
	fun converted(reports: Reports): ValidationReport = offlineRepository.convertReports(
		reports = reports,
		documentName = "document.pdf",
		anchorTypes = emptyMap(),
		trustSourcesOf = { emptyList() },
		trustedByList = { false },
	)

	test("a timestamp's qualification is the name DSS gives it, and none when DSS could not tell") {
		val reports = dssReports(timestampedPdf())
		val inDetailedReport = reports.detailedReportJaxb.signatureOrTimestampOrEvidenceRecord
			.filterIsInstance<XmlTimestamp>().single()

		fun shownFor(qualification: TimestampQualification?): String? {
			inDetailedReport.validationTimestampQualification =
				XmlValidationTimestampQualification().apply { timestampQualification = qualification }
			return converted(reports).timestamps.single().qualification
		}

		shownFor(TimestampQualification.QTSA) shouldBe "QTSA"
		shownFor(TimestampQualification.TSA) shouldBe "TSA"
		shownFor(TimestampQualification.NA).shouldBeNull()
		shownFor(null).shouldBeNull()
	}

	test("a timestamp that is no qualified one says why, once, inside a signature and beside it") {
		val timestamps = listOf(
			converted(dssReports(signedPdf(timestamps = offlineTsp))).signatures.single().timestamps.single(),
			converted(dssReports(timestampedPdf())).timestamps.single(),
		)
		val reason = "Unable to build a certificate chain up to a trusted list!"
		timestamps.forAll { timestamp ->
			timestamp.qualification.shouldBeNull()
			timestamp.qualificationErrors.count { it == reason } shouldBe 1
			timestamp.qualificationErrors shouldBe timestamp.qualificationErrors.distinct()
			(timestamp.errors + timestamp.warnings).map { it.english() } shouldNotContain reason
			timestamp.infos shouldNotContain reason
		}
	}

	test("what DSS says of a timestamp's qualification is read by its kind, and apart from its validation") {
		/** A message of DSS that reads [text]. */
		fun message(text: String): XmlMessage = XmlMessage().apply { value = text }

		val reports = dssReports(timestampedPdf())
		reports.detailedReportJaxb.signatureOrTimestampOrEvidenceRecord.filterIsInstance<XmlTimestamp>().single()
			.validationTimestampQualification = XmlValidationTimestampQualification().apply {
			timestampQualification = TimestampQualification.TSA
			conclusion = XmlConclusion().apply {
				errors += message("It is not granted.")
				errors += message("It is not granted.")
				warnings += message("The list is old.")
				infos += message("The list is from 2026.")
			}
		}

		val timestamp = converted(reports).timestamps.single()

		timestamp.qualificationErrors shouldBe listOf("It is not granted.")
		timestamp.qualificationWarnings shouldBe listOf("The list is old.")
		timestamp.qualificationInfos shouldBe listOf("The list is from 2026.")
	}

	/** The lines [DssValidationRepository] logs while [action] runs. */
	suspend fun logged(action: suspend () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.repository.DssValidationRepository") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			action()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.map { it.formattedMessage }
	}

	/** Validate a signed document with [store] as the trust store, under the profile `corp`. */
	suspend fun corpReport(store: TrustStore): ValidationReport = storeRepository(store).validateDocument(
		ValidationParameters(
			inputBytes = signedPdf(),
			inputName = "signed.pdf",
			resolvedConfig = policyConfig(ValidationPolicyType.DEFAULT_ETSI, null).copy(profileName = "corp"),
		)
	).shouldBeRight()

	test("a certificate of the trust store names each scope that holds it as the source of its trust") {
		suspend fun sourcesWith(vararg scopes: TrustScope): List<CertificateTrustSource> {
			val store = FileTrustStore(tempdir().toPath())
			scopes.forEach { store.add(it, caCert.encoded, TrustedCertificateType.CA).shouldBeRight() }
			return corpReport(store).signatures.single().certificate.chain.flatMap { it.trustedVia }
		}

		val corp = TrustScope.Profile("corp")
		sourcesWith(TrustScope.Global) shouldBe listOf(CertificateTrustSource.GlobalStore)
		sourcesWith(corp) shouldBe listOf(CertificateTrustSource.ProfileStore("corp"))
		sourcesWith(TrustScope.Global, corp) shouldBe
			listOf(CertificateTrustSource.GlobalStore, CertificateTrustSource.ProfileStore("corp"))
	}

	test("a trust store that cannot be read is named once in the notices, and vouches for nothing") {
		val directory = tempdir().toPath()
		FileTrustStore(directory).add(TrustScope.Global, caCert.encoded, TrustedCertificateType.CA).shouldBeRight()

		val readable = corpReport(FileTrustStore(directory))
		directory.resolve("contents.cbor").writeText("damaged")
		lateinit var unreadable: ValidationReport
		val log = logged { unreadable = corpReport(FileTrustStore(directory)) }

		readable.notices.shouldBeEmpty()
		readable.signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
		unreadable.notices shouldBe listOf(LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE))
		unreadable.tlWarnings.shouldBeEmpty()
		unreadable.overallResult shouldBe ValidationResult.INDETERMINATE
		unreadable.signatures.single().certificate.chain.flatMap { it.trustedVia }.shouldBeEmpty()
		log.single { it.startsWith("Validating without the trust store: ") } shouldContain "contents.cbor"
	}

	/** The notice that names each of [certificates] as one that could not be read. */
	fun noticesOf(vararg certificates: X509Certificate): List<LocalizableText> = certificates.map {
		LocalizableText.of(MessageKey.VALIDATION_TRUSTED_CERTIFICATE_UNREADABLE, it.subjectX500Principal.name)
	}

	test("each certificate of the trust store that cannot be read is named in a notice, and the others still count") {
		val tsaCert = tsaKeyStore.getCertificate(tsaAlias) as X509Certificate

		/** The report made with the certificate of the authority and that of the timestamp server's, [lost] deleted. */
		suspend fun reportWithout(vararg lost: X509Certificate): ValidationReport {
			val directory = tempdir().toPath()
			FileTrustStore(directory).run {
				add(TrustScope.Global, caCert.encoded, TrustedCertificateType.CA).shouldBeRight()
				add(TrustScope.Profile("corp"), tsaCert.encoded, TrustedCertificateType.TSA).shouldBeRight()
			}
			lost.forEach { directory.resolve("${certFingerprint(it.encoded)}.der").deleteExisting() }
			return corpReport(FileTrustStore(directory))
		}

		reportWithout().notices.shouldBeEmpty()
		val withoutOther = reportWithout(tsaCert)
		withoutOther.notices shouldBe noticesOf(tsaCert)
		withoutOther.tlWarnings.shouldBeEmpty()
		withoutOther.overallResult shouldBe ValidationResult.VALID
		val withoutIssuer = reportWithout(caCert)
		withoutIssuer.notices shouldBe noticesOf(caCert)
		withoutIssuer.overallResult shouldBe ValidationResult.INDETERMINATE
		reportWithout(caCert, tsaCert).notices shouldBe noticesOf(caCert, tsaCert)
	}

	test("a certificate that cannot be read in the trust store is not named as trusted through it") {
		val store = storeWith(caCert to TrustedCertificateType.CA)
		val lacking = object : TrustStore by store {
			override suspend fun resolveReadable(scope: TrustScope): OperationResult<ReadableTrust> =
				store.resolveReadable(scope).map { trust ->
					ReadableTrust(
						trust.anchors,
						trust.anchors.map { UnreadableTrustedCertificate(it.fingerprint, "CN=Lost", "locked") },
					)
				}
		}

		corpReport(lacking).signatures.single().certificate.chain.flatMap { it.trustedVia } shouldBe
			listOf(CertificateTrustSource.TrustedList(null))
	}

	test("a trust store that gives only a part of what it holds vouches for nothing either") {
		val whole = storeWith(caCert to TrustedCertificateType.CA)
		val failure = TrustStoreError.storageFailed(details = "locked").left()
		val partial = listOf<TrustStore>(
			object : TrustStore by whole {
				override suspend fun resolveReadable(scope: TrustScope): OperationResult<ReadableTrust> = failure
			},
			object : TrustStore by whole {
				override suspend fun list(scope: TrustScope): OperationResult<List<TrustedCertificate>> =
					if (scope == TrustScope.Global) failure else whole.list(scope)
			},
			object : TrustStore by whole {
				override suspend fun list(scope: TrustScope): OperationResult<List<TrustedCertificate>> =
					if (scope == TrustScope.Global) whole.list(scope) else failure
			},
		)

		corpReport(whole).overallResult shouldBe ValidationResult.VALID
		partial.map { corpReport(it) }.forAll { report ->
			report.notices shouldBe listOf(LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE))
			report.overallResult shouldBe ValidationResult.INDETERMINATE
			report.signatures.single().certificate.chain.flatMap { it.trustedVia }.shouldBeEmpty()
		}
	}

	test("a raw report DSS cannot write is left out and logged, and each of the others asked for is DSS's own") {
		val reports = mockk<Reports> {
			every { xmlDetailedReport } returns "<DetailedReport/>"
			every { xmlSimpleReport } throws IllegalStateException("cannot be marshalled")
			every { xmlDiagnosticData } returns "<DiagnosticData/>"
			every { xmlValidationReport } throws NoClassDefFoundError("missing/from/the/runtime")
		}

		logged {
			offlineRepository.extractRawReports(reports, RawReportFormat.entries.toSet()) shouldBe mapOf(
				RawReportFormat.XML_DETAILED to "<DetailedReport/>",
				RawReportFormat.XML_DIAGNOSTIC to "<DiagnosticData/>",
			)
		} shouldBe listOf(
			"DSS could not write its XML_SIMPLE report",
			"DSS could not write its XML_ETSI report",
		)
		offlineRepository.extractRawReports(reports, setOf(RawReportFormat.XML_DIAGNOSTIC)).keys shouldBe
			setOf(RawReportFormat.XML_DIAGNOSTIC)
	}

	test("the report and each raw report are made only while the time for the document is not used up") {
		val signed = dssReports(signedPdf())
		val timestamped = dssReports(timestampedPdf())
		val raw = mockk<Reports> { every { xmlSimpleReport } returns "<SimpleReport/>" }

		/** Whether [make] ends an operation whose time is used up. */
		fun isRefused(make: () -> Unit): Boolean = runCatching {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run(make)
		}.exceptionOrNull() is DocumentTooCostlyError

		isRefused { converted(signed) } shouldBe true
		isRefused { converted(timestamped) } shouldBe true
		isRefused { offlineRepository.extractRawReports(raw, setOf(RawReportFormat.XML_SIMPLE)) } shouldBe true
	}

	test("a disabled hash algorithm is warned of on a signature that uses it, whichever algorithm it is") {
		val reports = dssReports(signedPdf())
		val inDiagnosticData = reports.diagnosticDataJaxb.signatures.single().basicSignature

		for (hash in HashAlgorithm.entries) {
			inDiagnosticData.digestAlgoUsedToSignThisToken = DigestAlgorithm.forName(hash.dssName)
			val signature = converted(reports).signatures.single()
			val warning =
				LocalizableText.of(MessageKey.VALIDATION_HASH_DISABLED, signature.hashAlgorithm.shouldNotBeNull())
			val others = HashAlgorithm.entries.toSet() - hash

			withClue(hash) {
				offlineRepository.annotateDisabledAlgorithms(signature, setOf(hash), emptySet()).warnings shouldBe
					signature.warnings + warning
				offlineRepository.annotateDisabledAlgorithms(signature, others, emptySet()) shouldBe signature
			}
		}
	}

	test("a disabled encryption algorithm is warned of on a signature that uses it, whichever algorithm it is") {
		val reports = dssReports(signedPdf())
		val inDiagnosticData = reports.diagnosticDataJaxb.signatures.single().basicSignature

		for (encryption in EncryptionAlgorithm.entries) {
			inDiagnosticData.encryptionAlgoUsedToSignThisToken = encryption.toDss()
			val signature = converted(reports).signatures.single()
			val warning =
				LocalizableText.of(
					MessageKey.VALIDATION_ENCRYPTION_DISABLED,
					signature.encryptionAlgorithm.shouldNotBeNull(),
				)
			val others = EncryptionAlgorithm.entries.toSet() - encryption

			withClue(encryption) {
				offlineRepository.annotateDisabledAlgorithms(signature, emptySet(), setOf(encryption)).warnings shouldBe
					signature.warnings + warning
				offlineRepository.annotateDisabledAlgorithms(signature, emptySet(), others) shouldBe signature
			}
		}
	}

	test("an RSASSA-PSS signature is warned of when that algorithm is disabled, under a custom policy too") {
		val signed = signedPdf(DssEncryptionAlgorithm.RSASSA_PSS)
		val policy = renamedDefaultPolicy("Policy without RSASSA-PSS")

		suspend fun warningsWith(disabled: Set<EncryptionAlgorithm>): List<LocalizableText> =
			offlineRepository.validateDocument(
				ValidationParameters(
					inputBytes = signed,
					inputName = "signed.pdf",
					resolvedConfig = policyConfig(ValidationPolicyType.CUSTOM_FILE, policy.path)
						.copy(disabledEncryptionAlgorithms = disabled),
				)
			).shouldBeRight().signatures.single().warnings

		val warning = LocalizableText.of(MessageKey.VALIDATION_ENCRYPTION_DISABLED, "RSASSA_PSS")
		warningsWith(setOf(EncryptionAlgorithm.RSA_SSA_PSS)) shouldContain warning
		warningsWith(setOf(EncryptionAlgorithm.RSA)) shouldNotContain warning
	}

	test("a signature's time that DSS does not give is unknown, not a made-up date") {
		val reports = dssReports(signedPdf())
		val inSimpleReport = reports.simpleReportJaxb.signatureOrTimestampOrEvidenceRecord
			.filterIsInstance<XmlSignature>().single()

		converted(reports).signatures.single().signatureTime shouldBe inSimpleReport.bestSignatureTime.toKotlinInstant()
		inSimpleReport.bestSignatureTime = null
		converted(reports).signatures.single().signatureTime.shouldBeNull()
	}

	test("a timestamp's production time that DSS does not give is unknown, not a made-up date") {
		val reports = dssReports(timestampedPdf())
		val inDiagnosticData = reports.diagnosticDataJaxb.usedTimestamps.single()

		converted(reports).timestamps.single().productionTime shouldBe inDiagnosticData.productionTime.toKotlinInstant()
		inDiagnosticData.productionTime = null
		converted(reports).timestamps.single().productionTime.shouldBeNull()
	}
})

