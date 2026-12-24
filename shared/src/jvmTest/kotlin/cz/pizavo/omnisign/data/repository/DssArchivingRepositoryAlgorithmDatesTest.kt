package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.port.RenewalLock
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import eu.europa.esig.dss.diagnostic.SignatureWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.diagnostic.jaxb.XmlBasicSignature
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlDigestMatcher
import eu.europa.esig.dss.diagnostic.jaxb.XmlSigningCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlTimestamp
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.DigestMatcherType
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.enumerations.TimestampType
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.JsonPrimitive
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.File
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Verifies that [DssArchivingRepository] judges when the algorithms of an archive timestamp age out by the
 * expiration dates of the configuration the document is judged under, and that a cached verdict counts only under
 * the dates it was reached with.
 *
 * DSS's validator is replaced by one that finds a B-LTA document whose archive timestamp has a SHA-512 message
 * imprint and a signature with SHA-256 and a 4096-bit RSA key, and whose certificate outlasts every date used here.
 * Every date counts from today, and the global configuration dates the RSA keys itself, so that no date of the
 * bundled policy makes these tests fail one day.
 */
class DssArchivingRepositoryAlgorithmDatesTest : FunSpec({

	val tmpDir = tempdir()
	val today = Clock.System.todayIn(TimeZone.UTC)

	/** The day [days] days from now, as the configuration writes a date. */
	fun inDays(days: Int): String = today.plus(days, DateTimeUnit.DAY).toString()

	val rsaDates = mapOf("RSA:1900" to "2020-01-01", "RSA:3000" to inDays(3000))

	/** Constraints with [dates] as their overrides, at [level]. */
	fun constraints(dates: Map<String, String>, level: AlgorithmConstraintLevel? = null) = ValidationConfig(
		algorithmConstraints = AlgorithmConstraintsConfig(
			expirationLevel = level,
			expirationLevelAfterUpdate = level,
			expirationDateOverrides = dates,
		),
	)

	/** A configuration with [global] dates, in which the profile `corp` sets [profile] ones unless that is `null`. */
	fun configWith(
		global: Map<String, String> = emptyMap(),
		profile: Map<String, String>? = null,
		level: AlgorithmConstraintLevel? = null,
	): ResolvedConfig = ResolvedConfig.resolve(
		global = GlobalConfig(validation = constraints(rsaDates + global, level)),
		profile = profile?.let { ProfileConfig(name = "corp", validation = constraints(it)) },
		operationOverrides = null,
	).shouldBeRight()

	/** An archive timestamp as described on the class. */
	fun archiveTimestamp() = TimestampWrapper(
		XmlTimestamp().apply {
			id = "archive"
			type = TimestampType.DOCUMENT_TIMESTAMP
			signingCertificate = XmlSigningCertificate().apply {
				certificate = XmlCertificate().apply {
					id = "tsa"
					notAfter = Date((Clock.System.now() + 5000.days).toEpochMilliseconds())
				}
			}
			basicSignature = XmlBasicSignature().apply {
				digestAlgoUsedToSignThisToken = DigestAlgorithm.SHA256
				encryptionAlgoUsedToSignThisToken = EncryptionAlgorithm.RSA
				keyLengthUsedToSignThisToken = "4096"
			}
			digestMatchers.add(
				XmlDigestMatcher().apply {
					type = DigestMatcherType.MESSAGE_IMPRINT
					digestMethod = DigestAlgorithm.SHA512
				}
			)
		}
	)

	/** Have the validator find [signature] in a document from now on, or none when it is `null`. */
	fun validatorFinds(signature: SignatureWrapper?) {
		every { anyConstructed<PDFDocumentValidator>().validateDocument() } returns mockk {
			every { diagnosticData } returns mockk {
				every { signatures } returns listOfNotNull(signature)
				every { timestampList } returns listOf(archiveTimestamp())
			}
		}
	}

	/** A signature DSS reads at [format], whose certificate expired yesterday. */
	fun signatureAt(format: SignatureLevel): SignatureWrapper = mockk {
		every { signatureFormat } returns format
		every { signingCertificate } returns mockk {
			every { notAfter } returns Date((Clock.System.now() - 1.days).toEpochMilliseconds())
		}
	}

	/** A one-page PDF called [name], in which DSS itself would find no signature. */
	fun document(name: String): File = File(tmpDir, name).also { file ->
		PDDocument().use { pdf ->
			pdf.addPage(PDPage())
			pdf.save(file)
		}
	}

	/** A repository as a run creates it, which keeps its verdicts in [cache]. */
	fun repository(cache: FileRenewalCheckCache): DssArchivingRepository {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.buildPdfObjectFactory() } returns PdfBoxNativeObjectFactory()
		every { factory.buildLevelInspectionVerifier(any(), any()) } answers {
			CertificateVerifierResult(CommonCertificateVerifier())
		}
		val trustStore = mockk<TrustStore>()
		coEvery { trustStore.resolve(any()) } returns emptyList<ResolvedTrustAnchor>().right()
		return DssArchivingRepository(
			mockk<ConfigRepository>(), factory, DssWarningSanitizer(), TspErrorDetector(), RevocationErrorDetector(),
			DocumentInputErrorDetector(), trustStore, cache, SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		)
	}

	/** An empty cache with a file of its own. */
	fun newCache() = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))

	/** What this repository says of [file] under [config], with a renewal window of 90 days. */
	suspend fun DssArchivingRepository.assess(file: File, config: ResolvedConfig): RenewalAssessment =
		needsArchivalRenewal(file.absolutePath, 90, config).shouldBeRight()

	beforeSpec { mockkConstructor(PDFDocumentValidator::class) }
	beforeTest { validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA)) }
	afterSpec { unmockkConstructor(PDFDocumentValidator::class) }

	test("an algorithm ages out by the date the configuration gives it, whatever its severity") {
		val file = document("dates.pdf")
		for (algorithm in listOf("SHA512", "SHA256", "RSA:3000", "RSA")) {
			for (level in AlgorithmConstraintLevel.entries + null) {
				for (days in listOf(-30, 30)) {
					withClue("$algorithm in $days days at $level") {
						val config = configWith(mapOf(algorithm to inDays(days)), level = level)
						repository(newCache()).assess(file, config) shouldBe RenewalAssessment.needed(
							RenewalReason.ALGORITHM_WEAKENING,
							Instant.parse("${inDays(days)}T00:00:00Z"),
						)
					}
				}
				withClue("$algorithm in 400 days at $level") {
					val config = configWith(mapOf(algorithm to inDays(400)), level = level)
					repository(newCache()).assess(file, config) shouldBe RenewalAssessment.notNeeded()
				}
			}
		}
	}

	test("a document waits until the date its algorithm was given comes within the window") {
		val file = document("waits.pdf")
		val cache = newCache()
		val repo = repository(cache)
		val config = configWith(mapOf("SHA512" to inDays(400)))

		repo.assess(file, config) shouldBe RenewalAssessment.notNeeded()
		cache.get(file.absolutePath).shouldNotBeNull().earliestRenewalAt shouldBe
			Instant.parse("${inDays(400)}T00:00:00Z")
		repo.needsArchivalRenewal(file.absolutePath, 500, config).shouldBeRight().reason shouldBe
			RenewalReason.ALGORITHM_WEAKENING
	}

	test("a date the profile moves later lets a document wait") {
		val file = document("later.pdf")
		val config = configWith(mapOf("SHA512" to inDays(-30)), mapOf("SHA512" to inDays(400)))

		repository(newCache()).assess(file, config) shouldBe RenewalAssessment.notNeeded()
	}

	test("a profile that sets one date is judged by the global configuration's others too") {
		val file = document("profile.pdf")
		val repo = repository(newCache())

		repo.assess(file, configWith(mapOf("SHA512" to inDays(400)), mapOf("SHA256" to inDays(-30)))).need shouldBe
			RenewalNeed.NEEDED
		repo.assess(file, configWith(mapOf("SHA512" to inDays(-30)), mapOf("SHA256" to inDays(400)))).need shouldBe
			RenewalNeed.NEEDED
		repo.assess(file, configWith(mapOf("SHA512" to inDays(400)), mapOf("SHA256" to inDays(400)))).need shouldBe
			RenewalNeed.NOT_NEEDED
	}

	test("the jobs of one run judge the same document by the dates of their own profiles") {
		val dir = tempdir()
		val file = document("two-jobs.pdf").copyTo(File(dir, "two-jobs.pdf"))
		val glob = dir.absolutePath.replace('\\', '/') + "/*.pdf"
		val profiles = listOf(
			ProfileConfig(name = "strict", validation = constraints(mapOf("SHA512" to inDays(-30)))),
			ProfileConfig(name = "lenient", validation = constraints(mapOf("SHA512" to inDays(400)))),
		)
		val jobs = listOf("lenient", "strict", "lenient", "strict", null).mapIndexed { index, profile ->
			RenewalJob(name = "job$index", globs = listOf(glob), profile = profile)
		}
		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.loadConfig() } returns AppConfig(
			global = GlobalConfig(validation = constraints(rsaDates + mapOf("SHA256" to inDays(30)))),
			profiles = profiles.associate { profile ->
				val validation = constraints(
					mapOf("SHA256" to inDays(400)) +
						profile.validation!!.algorithmConstraints.expirationDateOverrides,
				)
				profile.name to profile.copy(validation = validation)
			},
			renewalJobs = jobs.associateBy { it.name },
		).right()
		val lock = mockk<RenewalLock> { every { tryAcquire() } returns AutoCloseable {} }
		val batch = RenewBatchUseCase(
			CheckArchivalRenewalUseCase(repository(newCache())), mockk(), configRepository, lock,
			mockk<RenewalRunRecordStore>(relaxed = true),
		)

		val result = batch(dryRun = true).shouldNotBeNull()

		result.jobs.map { job -> job.files.single().let { File(it.path) to it.status } } shouldBe listOf(
			file to RenewFileStatus.Status.SKIPPED,
			file to RenewFileStatus.Status.DRY_RUN,
			file to RenewFileStatus.Status.SKIPPED,
			file to RenewFileStatus.Status.DRY_RUN,
			file to RenewFileStatus.Status.DRY_RUN,
		)
	}

	test("the policy is loaded once for each set of dates, not once for each document") {
		mockkConstructor(AdESPolicy::class)
		try {
			val repo = repository(newCache())
			val files = listOf(document("first.pdf"), document("second.pdf"), document("third.pdf"))
			for (file in files) {
				repo.assess(file, configWith()).need shouldBe RenewalNeed.NOT_NEEDED
				repo.assess(file, configWith(profile = mapOf("SHA512" to inDays(-30)))).need shouldBe RenewalNeed.NEEDED
			}
			verify(exactly = 2) { anyConstructed<AdESPolicy>().cryptographicSuite(any()) }
		} finally {
			unmockkConstructor(AdESPolicy::class)
		}
	}

	test("a cached verdict is replayed while the dates are as they were, and judged again once one changed") {
		val file = document("cached.pdf")
		val before = configWith(mapOf("SHA512" to inDays(400)))

		/** The verdict under [config] in the run after one that found the document not due under `before`. */
		suspend fun nextRun(config: ResolvedConfig): RenewalNeed {
			val cacheFile = tempdir().toPath().resolve("cache.json")
			val cache = FileRenewalCheckCache(cacheFile)
			validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA))
			repository(cache).assess(file, before) shouldBe RenewalAssessment.notNeeded()
			cache.flush()
			validatorFinds(signature = null)
			return repository(FileRenewalCheckCache(cacheFile)).assess(file, config).need
		}

		nextRun(before) shouldBe RenewalNeed.NOT_NEEDED
		nextRun(configWith(mapOf("SHA512" to inDays(400)), level = AlgorithmConstraintLevel.WARN)) shouldBe
			RenewalNeed.NOT_NEEDED
		listOf(
			mapOf("SHA512" to inDays(399)),
			mapOf("SHA512" to inDays(-30)),
			mapOf("SHA512" to inDays(400), "RSA" to inDays(500)),
			emptyMap(),
		).map { nextRun(configWith(it)) } shouldBe List(4) { RenewalNeed.NO_SIGNATURE }
	}

	test("a verdict that a document can no longer be renewed is replayed under the same dates only") {
		val file = document("terminal.pdf")
		val cache = newCache()
		validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_T))
		repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.UNRECOVERABLE
		validatorFinds(signature = null)

		repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.UNRECOVERABLE
		repository(cache).assess(file, configWith(mapOf("SHA512" to inDays(400)))).need shouldBe
			RenewalNeed.NO_SIGNATURE
	}

	test("a verdict cached by a version that did not record the dates is judged again, then replayed") {
		val file = document("earlier-version.pdf")
		for (terminal in listOf(true, false)) {
			withClue("terminal: $terminal") {
				val cacheFile = tempdir().toPath().resolve("cache.json").toFile()
				cacheFile.writeText(
					"{${JsonPrimitive(file.absolutePath)}:{\"sizeBytes\":${file.length()}," +
						"\"lastModifiedMillis\":${file.lastModified()}," +
						"\"earliestRenewalAt\":\"2099-01-01T00:00:00Z\",\"terminal\":$terminal," +
						"\"profile\":null,\"profileRecorded\":true}}",
				)
				val cache = FileRenewalCheckCache(cacheFile.toPath())
				cache.get(file.absolutePath).shouldNotBeNull().terminal shouldBe terminal

				validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA))
				repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.NOT_NEEDED
				cache.get(file.absolutePath).shouldNotBeNull().terminal shouldBe false
				validatorFinds(signature = null)
				repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.NOT_NEEDED
			}
		}
	}

	test("a verdict reached without the policy's dates is not replayed") {
		val file = document("no-policy.pdf")
		val cache = newCache()
		mockkConstructor(AdESPolicy::class)
		try {
			every { anyConstructed<AdESPolicy>().cryptographicSuite(any()) } returns null
			repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.NOT_NEEDED
			validatorFinds(signature = null)
			repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.NO_SIGNATURE
		} finally {
			unmockkConstructor(AdESPolicy::class)
		}
	}
})
