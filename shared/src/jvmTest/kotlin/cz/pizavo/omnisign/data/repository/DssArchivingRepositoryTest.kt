package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ConfigLayer
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import eu.europa.esig.dss.diagnostic.SignatureWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.diagnostic.jaxb.*
import eu.europa.esig.dss.enumerations.*
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel
import eu.europa.esig.dss.pades.exception.ProtectedDocumentException
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Verifies [DssArchivingRepository] error handling and lightweight PDF inspection
 * using Arrow [arrow.core.Either] matchers.
 */
class DssArchivingRepositoryTest : FunSpec({
	
	val tmpDir = tempdir()
	
	val configRepository: ConfigRepository = mockk()
	val dssServiceFactory: DssServiceFactory = mockk(relaxed = true)
	
	val repository = DssArchivingRepository(configRepository, dssServiceFactory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(), DocumentInputErrorDetector(), FileTrustStore(tempdir().toPath()), mockk<RenewalCheckCache>(relaxed = true), SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()))

	val cryptographicSuite = AdESPolicy().cryptographicSuite()
	
	fun configWithoutTsa() = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA
		)
	)

	fun configWithTsa() = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA,
			timestampServer = cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig(url = "http://tsa.example/"),
		)
	)

	/** A PDF encrypted with an owner password, which needs [userPassword] to open unless that is blank. */
	fun encryptedPdfBytes(userPassword: String = "user-secret"): ByteArray {
		val out = java.io.ByteArrayOutputStream()
		PDDocument().use { doc ->
			doc.addPage(org.apache.pdfbox.pdmodel.PDPage())
			val policy = org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy(
				"owner-secret", userPassword, org.apache.pdfbox.pdmodel.encryption.AccessPermission(),
			).apply { encryptionKeyLength = 128 }
			doc.protect(policy)
			doc.save(out)
		}
		return out.toByteArray()
	}
	
	/**
	 * Create a minimal valid PDF file with no signatures.
	 */
	fun createPlainPdf(name: String): File {
		val file = File(tmpDir, name)
		PDDocument().use { doc ->
			doc.addPage(org.apache.pdfbox.pdmodel.PDPage())
			doc.save(file)
		}
		return file
	}
	
	/**
	 * Create a valid PDF whose catalog contains an **empty** `/DSS` dictionary entry.
	 *
	 * This is not a PAdES-BASELINE-LT document and must not be reported as one: the dictionary holds
	 * no revocation data, and there is not even a signature for it to cover. It stands in for the
	 * shape a failed B-LT augmentation leaves behind, which structure-reading tools mistake for LT.
	 */
	fun createPdfWithDssDictionary(name: String): File {
		val file = File(tmpDir, name)
		PDDocument().use { doc ->
			doc.addPage(org.apache.pdfbox.pdmodel.PDPage())
			doc.documentCatalog.cosObject.setItem(
				COSName.getPDFName("DSS"),
				COSDictionary()
			)
			doc.save(file)
		}
		return file
	}
	
	test("extendDocument returns ExtensionFailed when no TSA is configured") {
		coEvery { configRepository.getCurrentConfig() } returns configWithoutTsa()

		repository.extendDocument(
			ArchivingParameters(
				inputBytes = ByteArray(0),
				inputName = "signed.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T
			)
		).shouldBeLeft().shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
	}

	test("extendDocument blames no timestamp server for a failure that comes before one is resolved") {
		coEvery { configRepository.getCurrentConfig() } throws
				IllegalStateException("No timestamp token has been retrieved")

		repository.extendDocument(
			ArchivingParameters(
				inputBytes = ByteArray(0),
				inputName = "signed3.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
			)
		).shouldBeLeft().shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
			.details shouldBe "No timestamp token has been retrieved"
	}

	test("extendDocument passes on why the configuration does not resolve, for the frontend to translate") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(
				defaultHashAlgorithm = HashAlgorithm.SHA256,
				disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
			),
		)

		val error = repository.extendDocument(
			ArchivingParameters(
				inputBytes = ByteArray(0),
				inputName = "unresolvable.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
			)
		).shouldBeLeft().shouldBeInstanceOf<ArchivingError.ExtensionFailed>()

		error.text shouldBe
			ConfigurationError.hashSelectedButDisabled("SHA256", ConfigLayer.GLOBAL, listOf(ConfigLayer.GLOBAL)).text
		error.message shouldBe "Hash algorithm SHA256 is selected in global config but disabled in global config"
	}

	test("extendDocument refuses the target level B-B, which every signature has") {
		coEvery { configRepository.getCurrentConfig() } returns configWithoutTsa()

		repository.extendDocument(
			ArchivingParameters(
				inputBytes = ByteArray(0),
				inputName = "signed2.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_B
			)
		).shouldBeLeft() shouldBe ArchivingError.targetLevelNotHigher()
	}

	test("extendDocument returns MalformedDocument when the input is not a PDF") {
		coEvery { configRepository.getCurrentConfig() } returns configWithTsa()

		repository.extendDocument(
			ArchivingParameters(
				inputBytes = "this is plainly not a pdf".encodeToByteArray(),
				inputName = "not-a-pdf.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
			)
		).shouldBeLeft().shouldBeInstanceOf<ArchivingError.MalformedDocument>()
	}

	test("extendDocument returns EncryptedDocument when the PDF is password-protected") {
		every { dssServiceFactory.buildPdfObjectFactory() } returns eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory()
		coEvery { configRepository.getCurrentConfig() } returns configWithTsa()

		repository.extendDocument(
			ArchivingParameters(
				inputBytes = encryptedPdfBytes(),
				inputName = "encrypted.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
			)
		).shouldBeLeft().shouldBeInstanceOf<ArchivingError.EncryptedDocument>()
	}
	
	test("needsArchivalRenewal returns ExtensionFailed for a non-existent file") {
		repository.needsArchivalRenewal("/nonexistent/doc.pdf")
			.shouldBeLeft()
			.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
	}
	
	test("getDocumentTimestampInfo reports no timestamps and no LT data for a plain PDF") {
		val pdf = createPlainPdf("plain.pdf")
		val info = repository.getDocumentTimestampInfo(pdf.readBytes()).shouldBeRight()
		info.hasDocumentTimestamp.shouldBeFalse()
		info.containsLtData.shouldBeFalse()
		info.level.shouldBeNull()
	}

	test("getDocumentTimestampInfo does not read an empty DSS dictionary as LT data") {
		val pdf = createPdfWithDssDictionary("with-dss.pdf")
		val info = repository.getDocumentTimestampInfo(pdf.readBytes()).shouldBeRight()
		info.hasDocumentTimestamp.shouldBeFalse()
		info.containsLtData.shouldBeFalse()
		info.level.shouldBeNull()
	}

	/** A PDF whose one page draws enough to take up most of the file, whose objects PDFBox writes after it. */
	fun pdfWithLongPage(): ByteArray = PDDocument().use { doc ->
		val page = PDPage().also { doc.addPage(it) }
		PDPageContentStream(doc, page, PDPageContentStream.AppendMode.OVERWRITE, false).use { content ->
			repeat(500) { content.addRect(it.toFloat(), it.toFloat(), 1f, 1f) }
		}
		ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
	}

	test("getDocumentTimestampInfo returns MalformedDocument for a document that is no PDF") {
		mapOf(
			"text" to "this is not a PDF".encodeToByteArray(),
			"nothing" to ByteArray(0),
			"an archive" to byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64),
			"a web page" to "<!DOCTYPE html><html><body>404 Not Found<br></body></html>".encodeToByteArray(),
		).forEach { (name, bytes) ->
			withClue(name) {
				repository.getDocumentTimestampInfo(bytes).shouldBeLeft() shouldBe
					ArchivingError.malformedPdf(details = "input has no %PDF- header")
			}
		}
	}

	test("getDocumentTimestampInfo returns MalformedDocument for a PDF cut short, with PDFBox's reason") {
		val whole = pdfWithLongPage()
		repository.getDocumentTimestampInfo(whole).shouldBeRight()

		mapOf(
			"half of it" to whole.copyOf(whole.size / 2),
			"its header" to "%PDF-1.7\n".encodeToByteArray(),
			"half of an encrypted one" to encryptedPdfBytes().let { it.copyOf(it.size / 2) },
		).forEach { (name, bytes) ->
			withClue(name) {
				val error = repository.getDocumentTimestampInfo(bytes).shouldBeLeft()

				val cause = error.cause.shouldBeInstanceOf<IOException>()
				error shouldBe ArchivingError.malformedPdf(details = cause.message, cause = cause)
				error.details.shouldNotBeNull().shouldNotBeBlank()
			}
		}
	}

	test("getDocumentTimestampInfo inspects what is left of a PDF cut short that PDFBox can still open") {
		val whole = createPlainPdf("cut-after-the-page-tree.pdf").readBytes()

		repository.getDocumentTimestampInfo(whole.copyOf(whole.size / 2)).shouldBeRight()
			.hasDocumentTimestamp.shouldBeFalse()
	}

	test("getDocumentTimestampInfo returns EncryptedDocument for a PDF that needs a password to open") {
		val error = repository.getDocumentTimestampInfo(encryptedPdfBytes()).shouldBeLeft()

		val cause = error.cause.shouldBeInstanceOf<InvalidPasswordException>()
		error shouldBe ArchivingError.pdfEncrypted(details = cause.message, cause = cause)
	}

	test("getDocumentTimestampInfo inspects an encrypted PDF that opens without a password") {
		repository.getDocumentTimestampInfo(encryptedPdfBytes(userPassword = "")).shouldBeRight()
			.hasDocumentTimestamp.shouldBeFalse()
	}

	test("getDocumentTimestampInfo blames no sound PDF for a failure of the machine") {
		val fault = IOException("No space left on device")
		val factory = mockk<DssServiceFactory>(relaxed = true) {
			every { buildLevelInspectionVerifier(any(), any()) } throws fault
		}
		val onFaultyMachine = DssArchivingRepository(
			configRepository, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
			DocumentInputErrorDetector(), FileTrustStore(tempdir().toPath()), mockk<RenewalCheckCache>(relaxed = true),
			SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		)

		onFaultyMachine.getDocumentTimestampInfo(createPlainPdf("sound.pdf").readBytes()).shouldBeLeft() shouldBe
			ArchivingError.timestampInspectFailed(details = fault.message, cause = fault)
	}

	/**
	 * A repository over [trustStore] and [cache] whose level inspection runs on a plain verifier,
	 * for checking which configuration and anchors it is given and which cached verdicts it
	 * replays. A plain PDF it validates reads as [RenewalNeed.NO_SIGNATURE], so any other verdict
	 * for one can only have come from the cache.
	 */
	fun inspectingRepository(
		trustStore: TrustStore,
		cache: RenewalCheckCache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json")),
	): Pair<DssArchivingRepository, DssServiceFactory> {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.buildPdfObjectFactory() } returns PdfBoxNativeObjectFactory()
		every { factory.buildLevelInspectionVerifier(any(), any()) } answers {
			CertificateVerifierResult(CommonCertificateVerifier())
		}
		val repo = DssArchivingRepository(
			configRepository, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
			DocumentInputErrorDetector(), trustStore, cache, SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		)
		return repo to factory
	}

	val corpProfile = ProfileConfig(name = "corp")

	fun resolved(profile: ProfileConfig?): ResolvedConfig =
		ResolvedConfig.resolve(global = GlobalConfig(), profile = profile, operationOverrides = null).getOrNull()!!

	fun cachedNotNeeded(file: File, profile: String?) = RenewalCheckCacheEntry(
		sizeBytes = file.length(),
		lastModifiedMillis = file.lastModified(),
		earliestRenewalAt = Instant.parse("2099-01-01T00:00:00Z"),
		profile = profile,
		profileRecorded = true,
		untrustedTimestampsPassedOver = true,
		algorithmDates = RenewalAlgorithmDates(listOf(cryptographicSuite)).fingerprint,
	)

	test("the level inspection takes its anchors from the configuration it is given, not the active profile") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(),
			profiles = mapOf("corp" to corpProfile),
		)
		val corpAnchors = listOf(ResolvedTrustAnchor("ab", TrustedCertificateType.ANY, byteArrayOf(1)))
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(TrustScope.of("corp")) } returns corpAnchors.right()
		coEvery { trustStore.resolve(TrustScope.Global) } returns emptyList<ResolvedTrustAnchor>().right()
		val (repo, factory) = inspectingRepository(trustStore)
		val pdf = createPlainPdf("anchors-from-config.pdf")

		repo.getDocumentTimestampInfo(pdf.readBytes(), resolved(corpProfile)).shouldBeRight()
		repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(corpProfile)).shouldBeRight()

		verify(exactly = 2) {
			factory.buildLevelInspectionVerifier(match { it.profileName == "corp" }, corpAnchors)
		}
		verify(exactly = 0) { factory.buildLevelInspectionVerifier(matchNullable { it?.profileName != "corp" }, any()) }
	}

	test("without a configuration, the level inspection falls back to the active profile's anchors") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(),
			profiles = mapOf("corp" to corpProfile),
			activeProfile = "corp",
		)
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		val (repo, factory) = inspectingRepository(trustStore)

		repo.getDocumentTimestampInfo(createPlainPdf("active-fallback.pdf").readBytes()).shouldBeRight()

		coVerify(exactly = 1) { trustStore.resolve(TrustScope.of("corp")) }
		verify(exactly = 1) { factory.buildLevelInspectionVerifier(match { it.profileName == "corp" }, any()) }
	}

	test("a cached verdict is replayed only for the profile that reached it") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		val cache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))
		val (repo, _) = inspectingRepository(trustStore, cache)
		val pdf = createPlainPdf("cached-under-corp.pdf")
		cache.put(pdf.absolutePath, cachedNotNeeded(pdf, profile = "corp"))

		repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(corpProfile)).shouldBeRight()
			.need shouldBe RenewalNeed.NOT_NEEDED
		repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(null)).shouldBeRight()
			.need shouldBe RenewalNeed.NO_SIGNATURE
	}

	test("a cached verdict is not replayed when the configuration does not resolve") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(
				defaultHashAlgorithm = HashAlgorithm.SHA256,
				disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
			),
		)
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		val cache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))
		val (repo, _) = inspectingRepository(trustStore, cache)
		val pdf = createPlainPdf("cached-unresolvable.pdf")
		cache.put(pdf.absolutePath, cachedNotNeeded(pdf, profile = null))

		repo.needsArchivalRenewal(pdf.absolutePath).shouldBeRight().need shouldBe RenewalNeed.NO_SIGNATURE
	}

	test("a verdict reached without a configuration that resolves is not cached, as it lacks the trust anchors") {
		LoopbackSigning(tempdir()).use { scene ->
			val signer = scene.signer("Expired Signer", validForDays = -1)
			val anchors = scene.trusting(scene.signerCa, scene.timestampCa)
			val global = scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
			val config = ResolvedConfig.resolve(global, null, null).shouldBeRight()
			val signed = scene.signing(signer, anchors)
				.signDocument(scene.parameters(signer, SignatureLevel.PADES_BASELINE_B, config = config))
				.shouldBeRight()
			val file = File(tempdir(), "signed.pdf").apply { writeBytes(signed.outputBytes) }

			/** Whether the verdict that the document is past saving is cached when [active] is configured. */
			suspend fun cachedUnder(active: GlobalConfig): Boolean {
				val cache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))
				scene.archiving(anchors, cache, scene.configRepository(active)).needsArchivalRenewal(file.absolutePath)
					.shouldBeRight().need shouldBe RenewalNeed.UNRECOVERABLE
				return cache.get(file.absolutePath)?.terminal == true
			}

			cachedUnder(global).shouldBeTrue()
			cachedUnder(
				global.copy(
					defaultHashAlgorithm = HashAlgorithm.SHA256, disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
				),
			).shouldBeFalse()
		}
	}

	test("a verdict cached before profiles were recorded is not replayed, not even under the global configuration") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		val cache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))
		val (repo, _) = inspectingRepository(trustStore, cache)
		val pdf = createPlainPdf("cached-before-profiles.pdf")
		cache.put(pdf.absolutePath, cachedNotNeeded(pdf, profile = null).copy(profileRecorded = false))

		repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(null)).shouldBeRight()
			.need shouldBe RenewalNeed.NO_SIGNATURE
	}

	test("a verdict an earlier run left is replayed only while it is not due and the document is as it was") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		val pdf = createPlainPdf("cached-by-earlier-run.pdf")
		val current = cachedNotNeeded(pdf, profile = "corp")

		/** What a run finds for the document when the run before it left [entry] for it in the cache's file. */
		suspend fun needAfter(entry: RenewalCheckCacheEntry): RenewalNeed {
			val cacheFile = tempdir().toPath().resolve("cache.json")
			FileRenewalCheckCache(cacheFile).apply { put(pdf.absolutePath, entry) }.flush()
			val (repo, _) = inspectingRepository(trustStore, FileRenewalCheckCache(cacheFile))
			return repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(corpProfile)).shouldBeRight()
				.need
		}

		needAfter(current) shouldBe RenewalNeed.NOT_NEEDED
		listOf(
			current.copy(sizeBytes = current.sizeBytes - 1),
			current.copy(lastModifiedMillis = current.lastModifiedMillis - 1),
			current.copy(earliestRenewalAt = Clock.System.now() + 1.days),
			current.copy(sizeBytes = current.sizeBytes - 1, terminal = true),
		).map { needAfter(it) } shouldBe List(4) { RenewalNeed.NO_SIGNATURE }
	}

	test("a cached verdict is not replayed while the trust store cannot be read, whose error comes instead") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
		val unreadable = TrustStoreError.storageFailed("unreadable")
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns unreadable.left()
		val cache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))
		val (repo, _) = inspectingRepository(trustStore, cache)
		val pdf = createPlainPdf("cached-no-anchors.pdf")
		cache.put(pdf.absolutePath, cachedNotNeeded(pdf, profile = "corp"))

		repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(corpProfile)).shouldBeLeft() shouldBe
			unreadable
		cache.get(pdf.absolutePath) shouldBe cachedNotNeeded(pdf, profile = "corp")
	}

	test("a document whose only signature has no signing certificate is past help, and not one that can wait") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		val (repo, _) = inspectingRepository(trustStore)
		val pdf = File(tmpDir, "signed-without-certificate.pdf").apply { writeBytes(pdfSignedWithoutCertificate()) }

		repo.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(null)).shouldBeRight()
			.let { it.need to it.reason } shouldBe (RenewalNeed.UNRECOVERABLE to RenewalReason.SIGNATURES_BROKEN)
	}

	/**
	 * A repository whose configuration is read by [config] and whose trust anchors are resolved by
	 * [trustStore], the two suspending calls a cancellation of the calling coroutine is raised at.
	 */
	fun cancellableRepository(
		config: ConfigRepository,
		trustStore: TrustStore = FileTrustStore(tempdir().toPath()),
		factory: DssServiceFactory = dssServiceFactory,
	) =
		DssArchivingRepository(
			config, factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
			DocumentInputErrorDetector(), trustStore, mockk<RenewalCheckCache>(relaxed = true),
			SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		)

	/** A configuration repository whose read is cancelled. */
	fun cancelledConfig(): ConfigRepository = mockk {
		coEvery { getCurrentConfig() } throws CancellationException("cancelled while reading the configuration")
	}

	/** A trust store whose resolution is cancelled. */
	fun cancelledTrustStore(): TrustStore = mockk {
		coEvery { resolve(any()) } throws CancellationException("cancelled while resolving the trust anchors")
	}

	test("extendDocument passes on a cancellation rather than returning it as a failed extension") {
		shouldThrow<CancellationException> {
			cancellableRepository(cancelledConfig()).extendDocument(
				ArchivingParameters(
					inputBytes = ByteArray(0),
					inputName = "cancelled.pdf",
					targetLevel = SignatureLevel.PADES_BASELINE_T,
				)
			)
		}
	}

	test("needsArchivalRenewal passes on a cancellation, while it reads the configuration or the trust anchors") {
		val pdf = createPlainPdf("cancelled-renewal-check.pdf")

		shouldThrow<CancellationException> {
			cancellableRepository(cancelledConfig()).needsArchivalRenewal(pdf.absolutePath)
		}
		shouldThrow<CancellationException> {
			cancellableRepository(configRepository, cancelledTrustStore())
				.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = resolved(null))
		}
	}

	test("getDocumentTimestampInfo passes on a cancellation, while it reads the configuration or the trust anchors") {
		val pdf = createPlainPdf("cancelled-inspection.pdf").readBytes()

		shouldThrow<CancellationException> {
			cancellableRepository(cancelledConfig()).getDocumentTimestampInfo(pdf)
		}
		shouldThrow<CancellationException> {
			cancellableRepository(configRepository, cancelledTrustStore()).getDocumentTimestampInfo(pdf, resolved(null))
		}
	}

	/** How an extension fails when it is stopped by [exception] while the timestamp server is configured at [url]. */
	suspend fun failureOf(exception: Exception, url: String): ArchivingError {
		val factory = mockk<DssServiceFactory>(relaxed = true) { every { buildPdfObjectFactory() } throws exception }
		val pdf = createPlainPdf("tsa-url.pdf")
		return cancellableRepository(configRepository, factory = factory).extendDocument(
			ArchivingParameters(
				inputBytes = pdf.readBytes(),
				inputName = pdf.name,
				targetLevel = SignatureLevel.PADES_BASELINE_T,
				resolvedConfig = resolved(null).copy(timestampServer = TimestampServerConfig(url = url)),
			)
		).shouldBeLeft().shouldBeInstanceOf<ArchivingError>()
	}

	test("a failed timestamp request is reported without the credentials in the timestamp server's URL") {
		val url = "https://bob:secret@tsa.example.com/tsr?key=secret"
		val error = failureOf(
			IllegalStateException("Unable to process POST call for url [$url]. Reason : [HTTP 401]"),
			url,
		).shouldBeInstanceOf<ArchivingError.TimestampFailed>()

		error.message shouldBe
			"Timestamp server (https://...@tsa.example.com/tsr?...) failed to produce a timestamp token"
		error.details shouldBe
			"Unable to process POST call for url [https://...@tsa.example.com/tsr?...]. Reason : [HTTP 401]"
	}

	test("a timestamp server's URL that is no URI is reported as its error, without the credentials in it") {
		val url = "https://user:p^SECRET@example.org"
		val error = failureOf(shouldThrow<IllegalArgumentException> { URI.create(url) }, url)
			.shouldBeInstanceOf<ArchivingError.TimestampFailed>()

		error.message shouldBe "Timestamp server (https://...@example.org) failed to produce a timestamp token"
		error.details shouldBe "Illegal character in authority at index 14: https://...@example.org"
		error.kind shouldBe TimestampFailureKind.REJECTED
	}

	test("whatever stops an extension, its details name the timestamp server without the credentials in its URL") {
		val url = "https://bob:secret@tsa.example.com/tsr"
		listOf(
			ProtectedDocumentException("Failed at $url"),
			IllegalStateException("Failed at $url", IllegalStateException("There is not enough space")),
			IllegalStateException("Failed at $url", IllegalStateException("No CRL")),
			IllegalStateException("Failed at $url"),
		).map { failureOf(it, url) }.also { errors ->
			errors.map { it::class } shouldBe listOf(
				ArchivingError.EncryptedDocument::class,
				ArchivingError.ExtensionFailed::class,
				ArchivingError.RevocationInfoError::class,
				ArchivingError.ExtensionFailed::class,
			)
		}.forEach { it.details shouldBe "Failed at https://...@tsa.example.com/tsr" }
	}

	test("every operation returns a JVM error as its own failure, whose details name the error") {
		val missingClass = NoClassDefFoundError("jdk/net/Sockets")
		val factory = mockk<DssServiceFactory>(relaxed = true) {
			every { buildPdfObjectFactory() } throws missingClass
		}
		val repository = cancellableRepository(configRepository, factory = factory)
		val pdf = createPlainPdf("unlinked.pdf")
		val config = resolved(null).copy(timestampServer = TimestampServerConfig(url = "http://tsa.invalid"))

		val errors = listOf(
			repository.extendDocument(
				ArchivingParameters(
					inputBytes = pdf.readBytes(),
					inputName = pdf.name,
					targetLevel = SignatureLevel.PADES_BASELINE_T,
					resolvedConfig = config,
				)
			),
			repository.needsArchivalRenewal(pdf.absolutePath, resolvedConfig = config),
			repository.getDocumentTimestampInfo(pdf.readBytes(), config),
		).map { it.shouldBeLeft() }

		val details = "java.lang.NoClassDefFoundError: jdk/net/Sockets"
		errors shouldBe listOf(
			ArchivingError.extensionFailed(details, missingClass),
			ArchivingError.renewalCheckFailed(details, missingClass),
			ArchivingError.timestampInspectFailed(details, missingClass),
		)
	}

	val renewalThreshold = Instant.parse("2026-09-11T00:00:00Z")

	/** The expiry of a certificate that is due for renewal: before [renewalThreshold]. */
	val agingCert = Instant.parse("2026-09-01T00:00:00Z")

	/** The expiry of a certificate that is not: well after [renewalThreshold]. */
	val freshCert = Instant.parse("2027-09-01T00:00:00Z")

	/**
	 * Build a DSS [TimestampWrapper] over a hand-assembled [XmlTimestamp] for renewal-decision tests:
	 * [type] sets the timestamp category, [expiry] the signing certificate's `notAfter` (null = no
	 * resolvable signing certificate), and [covers] the ids of the timestamps this one seals.
	 */
	fun timestamp(
		id: String,
		type: TimestampType,
		expiry: Instant?,
		covers: List<String> = emptyList(),
		signatureDigest: DigestAlgorithm? = null,
		signatureEncryption: EncryptionAlgorithm? = null,
		signatureKeyLength: String? = null,
		messageImprintDigest: DigestAlgorithm? = null,
	): TimestampWrapper = TimestampWrapper(
		XmlTimestamp().apply {
			this.id = id
			this.type = type
			expiry?.let {
				signingCertificate = XmlSigningCertificate().apply {
					certificate = XmlCertificate().apply {
						this.id = "$id-cert"
						notAfter = Date(it.toEpochMilliseconds())
					}
				}
			}
			if (signatureDigest != null || signatureEncryption != null || signatureKeyLength != null) {
				basicSignature = XmlBasicSignature().apply {
					digestAlgoUsedToSignThisToken = signatureDigest
					encryptionAlgoUsedToSignThisToken = signatureEncryption
					keyLengthUsedToSignThisToken = signatureKeyLength
				}
			}
			messageImprintDigest?.let { imprint ->
				digestMatchers.add(
					XmlDigestMatcher().apply {
						this.type = DigestMatcherType.MESSAGE_IMPRINT
						this.digestMethod = imprint
					}
				)
			}
			timestampedObjects = covers.map { coveredId ->
				XmlTimestampedObject().apply {
					category = TimestampedObjectType.TIMESTAMP
					token = XmlTimestamp().apply { this.id = coveredId }
				}
			}
		}
	)

	test("needsRenewal skips a stale signature timestamp sealed by a fresh document timestamp") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
			timestamp("doc", TimestampType.DOCUMENT_TIMESTAMP, expiry = freshCert, covers = listOf("sig")),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NOT_NEEDED
	}

	test("needsRenewal triggers when a B-LT signature timestamp is aging and unsealed") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal triggers when the outermost document timestamp is aging") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert),
			timestamp("doc", TimestampType.DOCUMENT_TIMESTAMP, expiry = agingCert, covers = listOf("sig")),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal triggers for a signature added after archival that the seal does not cover") {
		val timestamps = listOf(
			timestamp("sig1", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert),
			timestamp("doc", TimestampType.DOCUMENT_TIMESTAMP, expiry = freshCert, covers = listOf("sig1")),
			timestamp("sig2", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal ignores an aged inner timestamp covered by a fresh outer timestamp in the chain") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
			timestamp("doc1", TimestampType.DOCUMENT_TIMESTAMP, expiry = agingCert, covers = listOf("sig")),
			timestamp("doc2", TimestampType.DOCUMENT_TIMESTAMP, expiry = freshCert, covers = listOf("sig", "doc1")),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NOT_NEEDED
	}

	test("needsRenewal returns false for a document with no timestamps") {
		repository.needsRenewal(emptyList(), renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NOT_NEEDED
	}

	test("needsRenewal reports undeterminable when the only relevant timestamp has an unresolvable signing cert") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = null),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.UNDETERMINABLE
	}

	test("needsRenewal prefers a clear renewal over an unresolvable signing cert") {
		val timestamps = listOf(
			timestamp("sig-unresolvable", TimestampType.SIGNATURE_TIMESTAMP, expiry = null),
			timestamp("sig-aging", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal ignores an unresolvable signing cert on a timestamp sealed by a fresh document timestamp") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = null),
			timestamp("doc", TimestampType.DOCUMENT_TIMESTAMP, expiry = freshCert, covers = listOf("sig")),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NOT_NEEDED
	}

	test("needsRenewal reports undeterminable when a safe timestamp coexists with an unresolvable uncovered one") {
		val timestamps = listOf(
			timestamp("sig-fresh", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert),
			timestamp("sig-unresolvable", TimestampType.SIGNATURE_TIMESTAMP, expiry = null),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.UNDETERMINABLE
	}

	test("needsRenewal triggers when a timestamp's message-imprint digest is obsolete") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert, messageImprintDigest = DigestAlgorithm.SHA1),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal triggers when a timestamp's signature digest algorithm is obsolete") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert, signatureDigest = DigestAlgorithm.SHA1),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal triggers when a timestamp's signature key size has aged out") {
		val timestamps = listOf(
			timestamp(
				"sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert,
				signatureDigest = DigestAlgorithm.SHA256, signatureEncryption = EncryptionAlgorithm.RSA,
				signatureKeyLength = "1024",
			),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal judges a signature digest alone when DSS does not know the size of the key") {
		val timestamps = listOf(
			timestamp(
				"sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert,
				signatureDigest = DigestAlgorithm.SHA1, signatureEncryption = EncryptionAlgorithm.RSA,
				signatureKeyLength = "?",
			),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal does not trigger for a current strong digest") {
		val timestamps = listOf(
			timestamp(
				"sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert,
				messageImprintDigest = DigestAlgorithm.SHA256, signatureDigest = DigestAlgorithm.SHA256,
			),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NOT_NEEDED
	}

	test("needsRenewal prefers algorithm renewal over an unresolvable signing cert") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = null, messageImprintDigest = DigestAlgorithm.SHA1),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NEEDED
	}

	test("needsRenewal ignores an obsolete algorithm on a timestamp sealed by a fresh document timestamp") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert, messageImprintDigest = DigestAlgorithm.SHA1),
			timestamp(
				"doc", TimestampType.DOCUMENT_TIMESTAMP, expiry = freshCert, covers = listOf("sig"),
				messageImprintDigest = DigestAlgorithm.SHA256,
			),
		)
		repository.needsRenewal(timestamps, renewalThreshold, cryptographicSuite) shouldBe RenewalDecision.NOT_NEEDED
	}

	test("earliestRenewalAt returns the soonest signing-cert expiry among relevant timestamps") {
		val timestamps = listOf(
			timestamp("sig1", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert),
			timestamp("sig2", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
		)
		repository.earliestRenewalAt(timestamps, cryptographicSuite) shouldBe agingCert
	}

	test("earliestRenewalAt ignores timestamps sealed by a fresh document timestamp") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = agingCert),
			timestamp("doc", TimestampType.DOCUMENT_TIMESTAMP, expiry = freshCert, covers = listOf("sig")),
		)
		repository.earliestRenewalAt(timestamps, cryptographicSuite) shouldBe freshCert
	}

	test("earliestRenewalAt reflects an algorithm expiry sooner than the signing cert") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = freshCert, messageImprintDigest = DigestAlgorithm.SHA1),
		)
		val due = repository.earliestRenewalAt(timestamps, cryptographicSuite)
		(due!! < freshCert).shouldBeTrue()
	}

	test("earliestRenewalAt returns null when a relevant timestamp's signing cert is unresolvable") {
		val timestamps = listOf(
			timestamp("sig", TimestampType.SIGNATURE_TIMESTAMP, expiry = null),
		)
		repository.earliestRenewalAt(timestamps, cryptographicSuite) shouldBe null
	}

	test("earliestRenewalAt returns null when no timestamp drives renewal") {
		repository.earliestRenewalAt(emptyList(), cryptographicSuite) shouldBe null
	}

	/**
	 * Build a DSS [SignatureWrapper] over a hand-assembled [XmlSignature] that DSS reads at [format],
	 * for the tests of [DssArchivingRepository.hasUsableSigningCertificateRevocation]. Its signing
	 * certificate expires at [certificateExpiry]; a null [certificateExpiry] leaves it unresolved. No
	 * revocation data is embedded for the certificate unless [revocationIssued] is given, which embeds
	 * one CRL issued then. A non-null [certHashMatch] gives that CRL a certHash extension, one that
	 * matches the certificate or not.
	 */
	fun signatureAt(
		format: DssSignatureLevel?,
		certificateExpiry: Instant? = freshCert,
		revocationIssued: Instant? = null,
		certHashMatch: Boolean? = null,
	): SignatureWrapper =
		SignatureWrapper(
			XmlSignature().apply {
				id = "sig"
				signatureFormat = format
				certificateExpiry?.let { expiry ->
					signingCertificate = XmlSigningCertificate().apply {
						certificate = XmlCertificate().apply {
							id = "sig-cert"
							notAfter = Date(expiry.toEpochMilliseconds())
							revocationIssued?.let { issued ->
								revocations.add(
									XmlCertificateRevocation().apply {
										revocation = XmlRevocation().apply {
											id = "crl"
											thisUpdate = Date(issued.toEpochMilliseconds())
											certHashMatch?.let { matches ->
												setCertHashExtensionPresent(true)
												setCertHashExtensionMatch(matches)
											}
										}
									},
								)
							}
						}
					}
				}
			}
		)

	test("a signing certificate with no revocation data needs none in a signature DSS reads at B-LT or higher") {
		repository.hasUsableSigningCertificateRevocation(signatureAt(DssSignatureLevel.PAdES_BASELINE_LT))
			.shouldBeTrue()
		repository.hasUsableSigningCertificateRevocation(signatureAt(DssSignatureLevel.PAdES_BASELINE_LTA))
			.shouldBeTrue()
	}

	test("no revocation data is not enough for a signing certificate in a signature below B-LT") {
		repository.hasUsableSigningCertificateRevocation(signatureAt(DssSignatureLevel.PAdES_BASELINE_T))
			.shouldBeFalse()
	}

	test("no revocation data is not enough in a signature outside the baseline levels, or of no level DSS names") {
		repository.hasUsableSigningCertificateRevocation(signatureAt(DssSignatureLevel.PKCS7_LT))
			.shouldBeFalse()
		repository.hasUsableSigningCertificateRevocation(signatureAt(null)).shouldBeFalse()
	}

	test("a signature whose signing certificate DSS could not resolve has no usable revocation data") {
		repository.hasUsableSigningCertificateRevocation(
			signatureAt(DssSignatureLevel.PAdES_BASELINE_LT, certificateExpiry = null),
		).shouldBeFalse()
	}

	test("revocation data for a signing certificate whose expiry is unknown is not usable, so it is refreshed") {
		val undated = XmlCertificate().apply {
			id = "undated-cert"
			revocations.add(
				XmlCertificateRevocation().apply {
					revocation = XmlRevocation().apply {
						id = "crl"
						thisUpdate = Date(freshCert.toEpochMilliseconds())
						setCertHashExtensionPresent(true)
						setCertHashExtensionMatch(true)
					}
				},
			)
		}
		val signature = SignatureWrapper(
			XmlSignature().apply {
				id = "sig"
				signatureFormat = DssSignatureLevel.PAdES_BASELINE_LT
				signingCertificate = XmlSigningCertificate().apply { certificate = undated }
			},
		)

		repository.hasUsableSigningCertificateRevocation(signature).shouldBeFalse()
	}

	test("revocation data issued while the signing certificate was valid is usable below B-LT too") {
		repository.hasUsableSigningCertificateRevocation(
			signatureAt(DssSignatureLevel.PAdES_BASELINE_T, revocationIssued = freshCert - 30.days),
		).shouldBeTrue()
	}

	test("revocation data issued after the signing certificate expired is not usable, at B-LT either") {
		repository.hasUsableSigningCertificateRevocation(
			signatureAt(DssSignatureLevel.PAdES_BASELINE_LT, revocationIssued = freshCert + 1.days),
		).shouldBeFalse()
	}

	test("revocation data issued after the signing certificate expired is usable when its certHash names the certificate") {
		repository.hasUsableSigningCertificateRevocation(
			signatureAt(DssSignatureLevel.PAdES_BASELINE_LT, revocationIssued = freshCert + 1.days, certHashMatch = true),
		).shouldBeTrue()
		repository.hasUsableSigningCertificateRevocation(
			signatureAt(DssSignatureLevel.PAdES_BASELINE_LT, revocationIssued = freshCert + 1.days, certHashMatch = false),
		).shouldBeFalse()
	}
})
