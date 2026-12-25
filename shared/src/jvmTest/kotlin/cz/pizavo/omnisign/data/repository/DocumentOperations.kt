package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.DssTokenService
import cz.pizavo.omnisign.data.service.Pkcs11Discoverer
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.platform.PasswordCallback
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * Signs, extends and validates documents for specs with the real repositories and the verifiers
 * [factory] builds, up to B-LT and without a trusted list, trusting what [trustStore] holds.
 *
 * It signs with a PKCS#12 file it writes into [directory]. Nothing can prompt or look for a token.
 *
 * @param timestampServer The address of the timestamp server, for operations that need one.
 * @param timeoutMillis The configured timeout of the OCSP and CRL requests.
 * @param workLimits How much computing time one operation may take.
 */
class DocumentOperations(
	private val factory: DssServiceFactory,
	private val trustStore: TrustStore,
	private val directory: File,
	timestampServer: String? = null,
	timeoutMillis: Int = 5_000,
	workLimits: DocumentWorkLimits = DocumentWorkLimits.FOR_ANYONES_DOCUMENTS,
) {

	/** The configuration of every operation. */
	val config = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_LT,
		timestampServer = timestampServer?.let { TimestampServerConfig(url = it) },
		ocsp = OcspConfig(timeout = timeoutMillis),
		crl = CrlConfig(timeout = timeoutMillis),
		validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
	)

	private val configRepository = mockk<ConfigRepository>().also {
		coEvery { it.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
	}

	/** What the renewal checks would keep of their answers, a cache that never holds any. */
	val renewalCache: RenewalCheckCache = mockk<RenewalCheckCache>(relaxed = true).also {
		every { it.get(any()) } returns null
	}

	private val guard = TimestampHashAlgorithmGuard(AlgorithmExpirationChecker())

	private val signing: DssSigningRepository by lazy {
		val discoverer = mockk<Pkcs11Discoverer>()
		every { discoverer.discoveryRunning } returns MutableStateFlow(false)
		every { discoverer.getCachedTokens() } returns emptyList()
		DssSigningRepository(
			DssTokenService(mockk<PasswordCallback>(), pkcs11Discoverer = discoverer), configRepository,
			mockk(relaxed = true), factory, AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(),
			DssLogCapture(), guard, Pkcs11TokenLocks(), signingKeyCheckerAt(), workLimits = workLimits,
		)
	}

	private val archiving = DssArchivingRepository(
		configRepository, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
		DocumentInputErrorDetector(), trustStore, renewalCache, SignatureSpaceErrorDetector(),
		DssLogCapture(), guard, workLimits,
	)

	private val validation =
		DssValidationRepository(factory, trustStore, DssWarningSanitizer(), DocumentInputErrorDetector(), workLimits)

	/** Sign [document] at [level] as [signer], with a signature that shows as [look] says, if it does. */
	suspend fun sign(
		signer: LoopbackPki.Member,
		document: ByteArray = LoopbackPki.unsignedPdf(),
		level: SignatureLevel = SignatureLevel.PADES_BASELINE_LT,
		look: VisibleSignatureParameters? = null,
	): OperationResult<SigningResult> = signing.signDocument(
		SigningParameters(
			inputBytes = document,
			inputName = "input.pdf",
			keystoreFile = File(directory, "${signer.name}.p12").apply { writeBytes(signer.p12()) }.path,
			keystorePassword = LoopbackPki.PASSWORD.sensitive(),
			signatureLevel = level,
			visibleSignature = look,
			resolvedConfig = config,
		)
	)

	/** Extend [document] to B-LT. */
	suspend fun extend(document: ByteArray): OperationResult<ArchivingResult> = archiving.extendDocument(
		ArchivingParameters(
			inputBytes = document,
			inputName = "signed.pdf",
			targetLevel = SignatureLevel.PADES_BASELINE_LT,
			resolvedConfig = config,
		)
	)

	/** Read which timestamps [document] has and at which level it is, for the dialog that extends it. */
	suspend fun inspect(document: ByteArray): OperationResult<DocumentTimestampInfo> =
		archiving.getDocumentTimestampInfo(document, config)

	/** Assess whether [document], written into [directory], is due for renewal. */
	suspend fun assessRenewal(document: ByteArray): OperationResult<RenewalAssessment> =
		archiving.needsArchivalRenewal(
			File(directory, "renewed.pdf").apply { writeBytes(document) }.path, renewalBufferDays = 30, config,
		)

	/** Validate [document], for a report in English with DSS's own reports in [rawReports]. */
	suspend fun validate(
		document: ByteArray,
		rawReports: Set<RawReportFormat> = emptySet(),
	): OperationResult<ValidationReport> = validation.validateDocument(
		ValidationParameters(
			inputBytes = document, inputName = "signed.pdf", resolvedConfig = config, language = "en",
			rawReportFormats = rawReports,
		)
	)
}
