package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * Verifies that the [cz.pizavo.omnisign.domain.model.result.SigningResult] of
 * [DssSigningRepository.signDocument] describes the signature just made rather than the document:
 * the PAdES level that signature reached and the identifier DSS gives it, under which a validation
 * report lists it, even when the document already carries a signature at a lower level. Also
 * verifies that [readCreatedSignature] parses with the PDF object factory it is given, what it gives
 * for a document without a signature or one it cannot parse, and what signing reports when the
 * signature cannot be read back. A class that turns out to be missing while the timestamp is requested
 * fails signing with an error that names the class, and is not blamed on the timestamp server.
 *
 * The committed end-to-end signer signs, opened from its PKCS#12 file, and the timestamps come from
 * a timestamp authority on the loopback interface, so nothing reaches the network.
 */
class DssSigningRepositoryCreatedSignatureTest : FunSpec({

	val password = "test1234"

	/** The bytes of the end-to-end fixture [name]. */
	fun resource(name: String): ByteArray =
		DssSigningRepositoryCreatedSignatureTest::class.java.getResourceAsStream("/e2e/$name")!!.use { it.readBytes() }

	val tsa = LocalTestTsa.start(resource("tsa.test.p12"), password)
	afterSpec { tsa.close() }

	val signerFile = tempfile(suffix = ".p12").apply { writeBytes(resource("signer.test.p12")) }
	val signerCertificate = KeyStore.getInstance("PKCS12").run {
		signerFile.inputStream().use { load(it, password.toCharArray()) }
		getCertificate(aliases().nextElement()) as X509Certificate
	}
	val token = TokenInfo(
		id = "file-signer", name = signerFile.name, type = TokenType.FILE,
		path = signerFile.absolutePath, requiresPin = false,
	)
	val signerAlias = pkcs11CertAlias(signerCertificate, token)

	/** A repository whose only token is the end-to-end signer's file and which reaches [tsa] through [loader]. */
	fun repository(loader: TimestampDataLoader = TimestampDataLoader()): DssSigningRepository {
		val entry = CertificateEntry(
			alias = signerAlias,
			subjectDN = signerCertificate.subjectX500Principal.name,
			issuerDN = signerCertificate.issuerX500Principal.name,
			serialNumber = signerCertificate.serialNumber.toString(),
			validFrom = signerCertificate.notBefore.toKotlinInstant(),
			validTo = signerCertificate.notAfter.toKotlinInstant(),
			keyUsages = emptyList(),
			tokenInfo = token,
		)
		val signingToken = {
			val dssToken = Pkcs12SignatureToken(signerFile, KeyStore.PasswordProtection(password.toCharArray()))
			object : SigningToken {
				override fun getDssToken(): Any = dssToken
				override fun close() = dssToken.close()
			}
		}
		val tokenService = mockk<TokenService>()
		coEvery { tokenService.discoverTokens() } returns listOf(token).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.loadCertificatesSilent(any(), any()) } returns listOf(entry).right()
		coEvery { tokenService.openSigningToken(any(), any()) } answers { signingToken().right() }
		coEvery { tokenService.getSigningToken(any(), any()) } answers { signingToken().right() }

		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())

		val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
		every { dssServiceFactory.buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
		every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
			CertificateVerifierResult(CommonCertificateVerifier())
		}
		every { dssServiceFactory.buildTspSource(any()) } answers {
			OnlineTSPSource(firstArg<TimestampServerConfig>().url).apply { setDataLoader(loader) }
		}

		return DssSigningRepository(
			tokenService, configRepository, mockk<CredentialStore>(relaxed = true), dssServiceFactory,
			AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), Pkcs11SessionCache(),
			SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
		)
	}

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): ByteArray = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/** Sign [input] at [level], with [tsa] as the timestamp server. */
	suspend fun DssSigningRepository.sign(level: SignatureLevel, input: ByteArray = plainPdf()) = signDocument(
		SigningParameters(
			inputBytes = input,
			inputName = "contract.pdf",
			certificateAlias = signerAlias,
			signatureLevel = level,
			resolvedConfig = ResolvedConfig.resolve(
				global = GlobalConfig(timestampServer = TimestampServerConfig(url = tsa.url)),
				profile = null,
				operationOverrides = null,
			).shouldBeRight(),
		)
	)

	/** The identifiers DSS gives the signatures of [pdf], as a validation of it lists them. */
	fun signatureIdsOf(pdf: ByteArray): List<String> =
		PDFDocumentValidator(InMemoryDocument(pdf)).apply {
			setCertificateVerifier(CommonCertificateVerifier(true))
			setPdfObjFactory(PdfBoxNativeObjectFactory())
		}.signatures.map { it.id }

	test("signing reports the identifier DSS gives the new signature, under which validation lists it") {
		val signed = repository().sign(SignatureLevel.PADES_BASELINE_B).shouldBeRight()

		signed.signatureId shouldBe signatureIdsOf(signed.outputBytes).single()
		signed.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_B.name
	}

	test("signing a document signed at a lower level reports the level and the identifier of the new signature") {
		val repository = repository()
		val earlier = repository.sign(SignatureLevel.PADES_BASELINE_B).shouldBeRight()

		val cosigned = repository.sign(SignatureLevel.PADES_BASELINE_T, input = earlier.outputBytes).shouldBeRight()

		cosigned.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_T.name
		val ids = signatureIdsOf(cosigned.outputBytes)
		ids shouldHaveSize 2
		cosigned.signatureId shouldBe (ids - earlier.signatureId).single()
		readCreatedSignature(cosigned.outputBytes, CommonCertificateVerifier(), PdfBoxNativeObjectFactory()) shouldBe
			CreatedSignature(cosigned.signatureId, SignatureLevel.PADES_BASELINE_T)
	}

	test("a class missing while the timestamp is requested fails signing by its name, not as the server's fault") {
		val loader = object : TimestampDataLoader() {
			override fun post(url: String, content: ByteArray): ByteArray = throw NoClassDefFoundError("jdk/net/Sockets")
		}

		val error = repository(loader).sign(SignatureLevel.PADES_BASELINE_T).shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.details shouldBe "java.lang.NoClassDefFoundError: jdk/net/Sockets"
	}

	test("signing reports the level and the identifier read back out of the document, not the level asked for") {
		mockkStatic(::readCreatedSignature)
		try {
			every { readCreatedSignature(any(), any(), any()) } returns
				CreatedSignature("S-READ-BACK", SignatureLevel.PADES_BASELINE_B)

			val signed = repository().sign(SignatureLevel.PADES_BASELINE_T).shouldBeRight()

			signed.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_B.name
			signed.signatureId shouldBe "S-READ-BACK"
		} finally {
			unmockkStatic(::readCreatedSignature)
		}
	}

	test("a signature that cannot be read back is reported at no level, under an identifier of its own") {
		mockkStatic(::readCreatedSignature)
		try {
			every { readCreatedSignature(any(), any(), any()) } returns null

			val signed = repository().sign(SignatureLevel.PADES_BASELINE_T).shouldBeRight()

			signed.signatureLevel shouldBe SigningResult.UNKNOWN_LEVEL
			signed.signatureId shouldMatch Regex("sig-contract-\\d+")
		} finally {
			unmockkStatic(::readCreatedSignature)
		}
	}

	test("reading the created signature back parses the document with the PDF object factory it is given") {
		val signed = repository().sign(SignatureLevel.PADES_BASELINE_B).shouldBeRight()
		val factory = spyk(PdfBoxNativeObjectFactory())

		readCreatedSignature(signed.outputBytes, CommonCertificateVerifier(), factory).shouldNotBeNull()

		verify(atLeast = 1) { factory.newPAdESSignatureService() }
	}

	test("reading the created signature back gives nothing for a document without a signature or not a PDF") {
		readCreatedSignature(plainPdf(), CommonCertificateVerifier(), PdfBoxNativeObjectFactory()).shouldBeNull()
		readCreatedSignature(
			"not a PDF".encodeToByteArray(),
			CommonCertificateVerifier(),
			PdfBoxNativeObjectFactory(),
		).shouldBeNull()
	}
})
