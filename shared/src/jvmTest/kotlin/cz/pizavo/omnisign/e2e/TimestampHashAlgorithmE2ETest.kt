package cz.pizavo.omnisign.e2e

import arrow.core.right
import cz.pizavo.omnisign.data.repository.*
import cz.pizavo.omnisign.data.repository.signingKeyCheckerAt
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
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
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.*
import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.jcajce.JcaX509CRLConverter
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.tsp.TSPAlgorithms
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Repository-level end-to-end test of the hash algorithm a timestamp request digests with, against
 * an in-process RFC 3161 TSA that, like the Portuguese Cartão de Cidadão server, supports SHA-256
 * alone and sends its refusal of any other algorithm with HTTP 400.
 *
 * It drives the production [DssSigningRepository] and [DssArchivingRepository] with the production
 * [DssServiceFactory.buildTspSource] and [DssServiceFactory.applyTimestampHashAlgorithm], so the
 * request carries the algorithm the timestamp server is set to and a refusal sent with an HTTP error
 * status still reaches DSS: the server's `badAlg` is reported with the remedy, where before only the
 * HTTP status was. It also checks that a timestamp hash algorithm the configuration disables, or
 * that has expired under a FAIL level, stops the operation before the server is called, and that one
 * expired under a WARN level is used with a warning.
 */
class TimestampHashAlgorithmE2ETest : FunSpec({

	val tmp = tempdir()
	val pass = "test1234"

	/** Copy the committed test fixture [name] into the spec's temporary folder and return the copy. */
	fun fixture(name: String): File {
		val bytes = TimestampHashAlgorithmE2ETest::class.java.getResourceAsStream("/e2e/$name")?.readBytes()
			?: error("Missing test fixture /e2e/$name")
		return File(tmp, name).also { it.writeBytes(bytes) }
	}

	val sha256 = TSPAlgorithms.SHA256
	val sha512 = TSPAlgorithms.SHA512
	val tsa = LocalTestTsa.start(
		fixture("tsa.test.p12").readBytes(),
		pass,
		acceptedDigests = setOf(sha256),
		refusalHttpStatus = 400,
	)
	afterSpec { tsa.close() }

	val signerP12 = fixture("signer.test.p12")
	val signerKeyStore = KeyStore.getInstance("PKCS12").apply {
		signerP12.inputStream().use { load(it, pass.toCharArray()) }
	}
	val signerCert = signerKeyStore.getCertificate(signerKeyStore.aliases().nextElement()) as X509Certificate
	val fileToken = TokenInfo(
		id = "e2e-file", name = "signer.test.p12", type = TokenType.FILE,
		path = signerP12.absolutePath, requiresPin = false,
	)
	val certEntry = CertificateEntry(
		alias = pkcs11CertAlias(signerCert, fileToken),
		subjectDN = signerCert.subjectX500Principal.name,
		issuerDN = signerCert.issuerX500Principal.name,
		serialNumber = signerCert.serialNumber.toString(),
		validFrom = signerCert.notBefore.toKotlinInstant(),
		validTo = signerCert.notAfter.toKotlinInstant(),
		keyUsages = emptyList(),
		tokenInfo = fileToken,
	)

	val caKeyStore = KeyStore.getInstance("PKCS12").apply {
		fixture("ca.test.p12").inputStream().use { load(it, pass.toCharArray()) }
	}
	val caAlias = caKeyStore.aliases().nextElement()
	val caKey = caKeyStore.getKey(caAlias, pass.toCharArray()) as PrivateKey
	val caCert = caKeyStore.getCertificate(caAlias) as X509Certificate

	val crl: X509CRL = run {
		val now = Date()
		val builder = X509v2CRLBuilder(JcaX509CertificateHolder(caCert).subject, Date(now.time - 86_400_000L))
		builder.setNextUpdate(Date(now.time + 86_400_000L * 3650))
		val contentSigner = JcaContentSignerBuilder("SHA256withRSA").setProvider("BC").build(caKey)
		JcaX509CRLConverter().setProvider("BC").getCRL(builder.build(contentSigner))
	}

	/** A verifier that trusts the test CA and knows its CRL offline, with every alert silenced. */
	fun trustAndRevocationVerifier(): CommonCertificateVerifier =
		CommonCertificateVerifier().apply {
			setTrustedCertSources(
				CommonTrustedCertificateSource().apply { addCertificate(DSSUtils.loadCertificate(caCert.encoded)) },
			)
			crlSource = ExternalResourcesCRLSource(InMemoryDocument(crl.encoded))
			isCheckRevocationForUntrustedChains = false
			alertOnMissingRevocationData = null
			alertOnUncoveredPOE = null
			alertOnInvalidTimestamp = null
			alertOnNoRevocationAfterBestSignatureTime = null
			alertOnRevokedCertificate = null
		}

	/** A signing token over the signer's PKCS#12, opened afresh for every request. */
	fun realSigningToken(): SigningToken {
		val token = Pkcs12SignatureToken(signerP12, KeyStore.PasswordProtection(pass.toCharArray()))
		return object : SigningToken {
			override fun getDssToken(): Any = token
			override fun close() = token.close()
		}
	}

	val tokenService = mockk<TokenService>()
	coEvery { tokenService.discoverTokens() } returns listOf(fileToken).right()
	coEvery { tokenService.probeTokenPresent(any()) } returns true
	coEvery { tokenService.loadCertificatesSilent(any(), any()) } returns listOf(certEntry).right()
	coEvery { tokenService.getSigningToken(any(), any()) } answers { realSigningToken().right() }
	coEvery { tokenService.openSigningToken(any(), any()) } answers { realSigningToken().right() }

	val configRepository = mockk<ConfigRepository>()
	coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())

	val productionFactory = DssServiceFactory(mockk(relaxed = true))
	val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
	every { dssServiceFactory.buildPdfObjectFactory() } answers { productionFactory.buildPdfObjectFactory() }
	every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(trustAndRevocationVerifier())
	}
	every { dssServiceFactory.buildExtendCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(trustAndRevocationVerifier().apply {
			alertOnMissingRevocationData = arg<() -> StatusAlert>(2)()
		})
	}
	every { dssServiceFactory.buildLevelInspectionVerifier(any(), any()) } answers {
		CertificateVerifierResult(trustAndRevocationVerifier())
	}
	every { dssServiceFactory.buildTspSource(any()) } answers { productionFactory.buildTspSource(firstArg()) }
	every { dssServiceFactory.applyTimestampContentSize(any()) } answers {
		productionFactory.applyTimestampContentSize(firstArg())
	}
	every { dssServiceFactory.applyTimestampHashAlgorithm(any(), any()) } answers {
		productionFactory.applyTimestampHashAlgorithm(firstArg(), secondArg())
	}

	val checker = AlgorithmExpirationChecker()
	val signingRepository = DssSigningRepository(
		tokenService, configRepository, mockk<CredentialStore>(relaxed = true), dssServiceFactory,
		checker, DssWarningSanitizer(), TspErrorDetector(),
		FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), Pkcs11SessionCache(),
		SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(checker), Pkcs11TokenLocks(),
		signingKeyCheckerAt(),
	)
	val archivingRepository = DssArchivingRepository(
		configRepository, dssServiceFactory, DssWarningSanitizer(), TspErrorDetector(),
		RevocationErrorDetector(), DocumentInputErrorDetector(), FileTrustStore(tempdir().toPath()),
		mockk<RenewalCheckCache>(relaxed = true), SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(checker),
	)

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): ByteArray {
		val out = ByteArrayOutputStream()
		PDDocument().use { doc ->
			doc.addPage(PDPage())
			doc.save(out)
		}
		return out.toByteArray()
	}

	/**
	 * The configuration that timestamps through the test TSA with [hash], or with the default when
	 * it is `null`, and with [constraints] and [disabled] hash algorithms.
	 */
	fun config(
		hash: HashAlgorithm? = null,
		constraints: AlgorithmConstraintsConfig = AlgorithmConstraintsConfig(),
		disabled: Set<HashAlgorithm> = emptySet(),
	): ResolvedConfig = ResolvedConfig.resolve(
		global = GlobalConfig(
			timestampServer = TimestampServerConfig(url = tsa.url).let { server ->
				hash?.let { server.copy(hashAlgorithm = it) } ?: server
			},
			disabledHashAlgorithms = disabled,
			validation = ValidationConfig(algorithmConstraints = constraints),
		),
		profile = null,
		operationOverrides = null,
	).getOrNull()!!

	/** Sign a plain PDF at [level] under [resolved]. */
	suspend fun sign(resolved: ResolvedConfig, level: SignatureLevel = SignatureLevel.PADES_BASELINE_T) =
		signingRepository.signDocument(
			SigningParameters(
				inputBytes = plainPdf(),
				inputName = "input.pdf",
				certificateAlias = certEntry.alias,
				signatureLevel = level,
				addTimestamp = level != SignatureLevel.PADES_BASELINE_B,
				resolvedConfig = resolved,
			)
		)

	/** Extend a PDF signed at B-B to B-T under [resolved]. */
	suspend fun extendToBaselineT(resolved: ResolvedConfig) =
		archivingRepository.extendDocument(
			ArchivingParameters(
				inputBytes = sign(config(), SignatureLevel.PADES_BASELINE_B).shouldBeRight().outputBytes,
				inputName = "signed.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
				resolvedConfig = resolved,
			)
		)

	/** The message imprint algorithms of the requests the TSA receives while [operation] runs. */
	suspend fun digestsSentBy(operation: suspend () -> Unit): List<ASN1ObjectIdentifier> {
		val before = tsa.requestedDigests.size
		operation()
		return tsa.requestedDigests.drop(before)
	}

	test("signing at B-T with the default hash algorithm reports the refusal the server sent with HTTP 400") {
		lateinit var error: SigningError.TimestampError
		digestsSentBy {
			error = sign(config()).shouldBeLeft().shouldBeInstanceOf<SigningError.TimestampError>()
		} shouldContainOnly listOf(sha512)
		val text = error.text.shouldBeInstanceOf<LocalizableText.Keyed>()
		text.key shouldBe MessageKey.TIMESTAMP_HASH_REJECTED
		val message = text.english()
		message shouldContain "rejected the request: badAlg"
		message shouldContain "does not accept SHA512"
		message shouldContain "such as SHA256"
	}

	test("signing at B-T with the timestamp server set to SHA-256 gets a token digested with SHA-256") {
		digestsSentBy {
			sign(config(HashAlgorithm.SHA256)).shouldBeRight().signatureLevel shouldBe "PADES_BASELINE_T"
		} shouldContainOnly listOf(sha256)
	}

	test("extension to B-T with the default hash algorithm reports the refusal as an unsupported algorithm") {
		val failure = extendToBaselineT(config()).shouldBeLeft().shouldBeInstanceOf<ArchivingError.TimestampFailed>()
		failure.kind shouldBe TimestampFailureKind.UNSUPPORTED_ALGORITHM
		val text = failure.text.shouldBeInstanceOf<LocalizableText.Keyed>()
		text.key shouldBe MessageKey.TIMESTAMP_HASH_REJECTED
		text.english() shouldContain "does not accept SHA512"
	}

	test("extension to B-T with the timestamp server set to SHA-256 succeeds") {
		digestsSentBy {
			extendToBaselineT(config(HashAlgorithm.SHA256)).shouldBeRight().newSignatureLevel shouldBe "PADES_BASELINE_T"
		} shouldContainOnly listOf(sha256)
	}

	test("a timestamp hash algorithm the configuration disables stops signing before the server is called") {
		digestsSentBy {
			sign(config(HashAlgorithm.SHA384, disabled = setOf(HashAlgorithm.SHA384)))
				.shouldBeLeft().shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
				.text shouldBe LocalizableText.of(MessageKey.CONFIG_TIMESTAMP_HASH_DISABLED, "SHA384")
		}.shouldBeEmpty()
	}

	test("signing at B-B is not stopped by a timestamp hash algorithm the configuration disables") {
		sign(config(HashAlgorithm.SHA384, disabled = setOf(HashAlgorithm.SHA384)), SignatureLevel.PADES_BASELINE_B)
			.shouldBeRight()
	}

	test("a timestamp hash algorithm expired under a FAIL level stops extension before the server is called") {
		val expired = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationDateOverrides = mapOf(HashAlgorithm.SHA256.name to "2020-01-01"),
		)
		digestsSentBy {
			extendToBaselineT(config(HashAlgorithm.SHA256, expired))
				.shouldBeLeft().shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
				.text shouldBe LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "SHA256", "2020-01-01")
		}.shouldBeEmpty()
	}

	test("a timestamp hash algorithm expired under a WARN level is used, with a warning") {
		val expired = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.WARN,
			expirationDateOverrides = mapOf(HashAlgorithm.SHA256.name to "2020-01-01"),
		)
		lateinit var warnings: List<String>
		digestsSentBy {
			warnings = extendToBaselineT(config(HashAlgorithm.SHA256, expired)).shouldBeRight().rawWarnings
		} shouldContainOnly listOf(sha256)
		warnings.filter { "Timestamp hash algorithm SHA256 expired on 2020-01-01" in it }.shouldNotBeEmpty()
	}
})
