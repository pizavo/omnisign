package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore

/**
 * Verifies that signing and extension under a WARN level hand their warnings about an expired hash
 * algorithm on by message key, the one of the signature and the one of the timestamp request each
 * with its own, so that the desktop and web apps can show them in the user's language, and that the
 * raw warnings, which the CLI prints, hold their English. Under a FAIL level both are refused with
 * the key of the timestamp's before the timestamp server is asked, and under a level below WARN both go
 * on and say nothing. The warnings about trusted lists
 * that could not be used follow those about the hashes in the same two ways, each of them once.
 *
 * The signer and the timestamp server use the committed end-to-end keys, and the server answers on
 * the loopback interface, so nothing reaches the network. A mock hands the signer's PKCS#12 file out
 * as the only token there is.
 */
class ExpiredHashWarningTest : FunSpec({

	val password = "test1234"

	/** The committed end-to-end key file [name]. */
	fun resource(name: String): ByteArray =
		ExpiredHashWarningTest::class.java.getResourceAsStream("/e2e/$name")!!.use { it.readBytes() }

	val keystore = File(tempdir(), "signer.p12").apply { writeBytes(resource("signer.test.p12")) }
	val trustStore = FileTrustStore(tempdir().toPath())
	val tsa = LocalTestTsa.start(resource("tsa.test.p12"), password)
	afterSpec { tsa.close() }

	val listNotRefreshed =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "2 trusted lists", "lists.example")
	val listUnverified =
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED, "1 trusted list", "school.example")

	val factory = mockk<DssServiceFactory>(relaxed = true)
	every { factory.buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
	every { factory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(CommonCertificateVerifier(), listOf(listNotRefreshed, listUnverified))
	}
	every { factory.buildExtendCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(CommonCertificateVerifier(), listOf(listNotRefreshed, listUnverified))
	}
	every { factory.buildTspSource(any()) } answers {
		OnlineTSPSource(firstArg<TimestampServerConfig>().url).apply { setDataLoader(TimestampDataLoader()) }
	}

	val tokenService = mockk<TokenService>()
	coEvery { tokenService.discoverTokens() } returns listOf(
		TokenInfo("signer", keystore.name, TokenType.FILE, keystore.absolutePath, requiresPin = false)
	).right()
	coEvery { tokenService.probeTokenPresent(any()) } returns true
	coEvery { tokenService.openSigningToken(any(), any()) } answers {
		val connection = Pkcs12SignatureToken(keystore, KeyStore.PasswordProtection(password.toCharArray()))
		object : SigningToken {
			override fun getDssToken(): Any = connection
			override fun close() = connection.close()
		}.right()
	}

	val signing = DssSigningRepository(
		tokenService, mockk(), mockk(relaxed = true), factory,
		AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
	)
	val configRepository = mockk<ConfigRepository>()
	coEvery { configRepository.getCurrentConfig() } returns AppConfig()

	val archiving = DssArchivingRepository(
		configRepository, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
		DocumentInputErrorDetector(), trustStore, mockk(relaxed = true), SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
	)

	/**
	 * A configuration that signs with SHA-256 and has timestamp requests digested with SHA-512, of
	 * which [expired] ones expired on 1 January 2020 under [level].
	 */
	fun configured(
		level: AlgorithmConstraintLevel,
		expired: Set<HashAlgorithm> = setOf(HashAlgorithm.SHA256, HashAlgorithm.SHA512),
	): ResolvedConfig = ResolvedConfig.resolve(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			timestampServer = TimestampServerConfig(url = tsa.url, hashAlgorithm = HashAlgorithm.SHA512),
			validation = ValidationConfig(
				checkRevocation = false,
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevel = level,
					expirationDateOverrides = expired.associate { it.name to "2020-01-01" },
				),
			),
		),
		profile = null,
		operationOverrides = null,
	).shouldBeRight()

	val lenient = configured(AlgorithmConstraintLevel.WARN)

	val signatureHashExpired = LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "SHA256", "2020-01-01")
	val timestampHashExpired = LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "SHA512", "2020-01-01")

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/** Sign a plain PDF at [level] under [config]. */
	suspend fun signAt(level: SignatureLevel, config: ResolvedConfig = lenient) = signing.signDocument(
		SigningParameters(
			inputBytes = plainPdf(),
			inputName = "input.pdf",
			signatureLevel = level,
			resolvedConfig = config,
		)
	)

	/** Sign a plain PDF at B-B, and extend it to B-T under [config]. */
	suspend fun extendUnder(config: ResolvedConfig) = archiving.extendDocument(
		ArchivingParameters(
			inputBytes = signAt(SignatureLevel.PADES_BASELINE_B).shouldBeRight().outputBytes,
			inputName = "signed.pdf",
			targetLevel = SignatureLevel.PADES_BASELINE_T,
			resolvedConfig = config,
		)
	)

	/** The summaries among [warnings] that tell of an expired hash algorithm, in any form. */
	fun aboutExpiry(warnings: List<AnnotatedWarning>): List<LocalizableText> =
		warnings.map { it.summary }.filter { "expired on" in it.english() }

	/** The summaries among [warnings] that read in English as one of [expected] does, in any form. */
	fun readingAs(warnings: List<AnnotatedWarning>, expected: List<LocalizableText>): List<LocalizableText> =
		warnings.map { it.summary }.filter { summary -> expected.any { it.english() == summary.english() } }

	test("a signature with a timestamp warns by key of the expired hash of each, and in English in the raw list") {
		val result = signAt(SignatureLevel.PADES_BASELINE_T).shouldBeRight()

		aboutExpiry(result.annotatedWarnings).shouldContainExactly(signatureHashExpired, timestampHashExpired)
		result.rawWarnings.shouldContainAll(signatureHashExpired.english(), timestampHashExpired.english())
	}

	test("under a level below WARN a signature and an extension with expired hashes say nothing about them") {
		for (level in listOf(AlgorithmConstraintLevel.INFORM, AlgorithmConstraintLevel.IGNORE)) {
			withClue(level) {
				val signed = signAt(SignatureLevel.PADES_BASELINE_T, configured(level)).shouldBeRight()
				aboutExpiry(signed.annotatedWarnings).shouldBeEmpty()
				signed.rawWarnings.filter { "expired on" in it }.shouldBeEmpty()

				val extended = extendUnder(configured(level)).shouldBeRight()
				aboutExpiry(extended.annotatedWarnings).shouldBeEmpty()
				extended.rawWarnings.filter { "expired on" in it }.shouldBeEmpty()
			}
		}
	}

	test("an extension warns by key of the timestamp's expired hash alone, and in English in the raw list") {
		val result = extendUnder(lenient).shouldBeRight()

		aboutExpiry(result.annotatedWarnings).shouldContainExactly(timestampHashExpired)
		result.rawWarnings shouldContain timestampHashExpired.english()
		result.rawWarnings shouldNotContain signatureHashExpired.english()
	}

	test("a signature warns by key of each trusted list that could not be used, after the expired hashes") {
		val expected = listOf(signatureHashExpired, timestampHashExpired, listNotRefreshed, listUnverified)

		val result = signAt(SignatureLevel.PADES_BASELINE_T).shouldBeRight()

		readingAs(result.annotatedWarnings, expected) shouldBe expected
		result.rawWarnings.take(expected.size) shouldBe expected.map { it.english() }
		result.rawWarnings.drop(expected.size).shouldNotContainAnyOf(expected.map { it.english() })
	}

	test("an extension warns by key of each trusted list that could not be used, after the expired hash") {
		val expected = listOf(timestampHashExpired, listNotRefreshed, listUnverified)

		val result = extendUnder(lenient).shouldBeRight()

		readingAs(result.annotatedWarnings, expected) shouldBe expected
		result.rawWarnings.take(expected.size) shouldBe expected.map { it.english() }
		result.rawWarnings.drop(expected.size).shouldNotContainAnyOf(expected.map { it.english() })
	}

	test("under a FAIL level the timestamp's expired hash stops signing and extension before the server is asked") {
		val strict = configured(AlgorithmConstraintLevel.FAIL, expired = setOf(HashAlgorithm.SHA512))
		val requestsBefore = tsa.requestedDigests.size

		listOf(signAt(SignatureLevel.PADES_BASELINE_T, strict), extendUnder(strict)).forEach {
			it.shouldBeLeft().shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
					timestampHashExpired
		}
		tsa.requestedDigests shouldHaveSize requestsBefore
	}
})
