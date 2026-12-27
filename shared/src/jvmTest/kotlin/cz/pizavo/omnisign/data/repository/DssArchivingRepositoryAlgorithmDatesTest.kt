package cz.pizavo.omnisign.data.repository

import arrow.core.right
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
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
import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.enumerations.TimestampType
import eu.europa.esig.dss.i18n.I18nProvider
import eu.europa.esig.dss.i18n.MessageTag
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.validation.process.bbb.aov.cc.DigestAlgorithmCryptographicChecker
import eu.europa.esig.dss.validation.process.bbb.aov.cc.SignatureAlgorithmCryptographicChecker
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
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
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Date
import java.util.Locale
import ch.qos.logback.classic.Level as LogLevel
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Verifies that [DssArchivingRepository] judges when the algorithms of an archive timestamp age out by the
 * expiration dates of the configuration the document is judged under, those in a custom policy file included, and
 * that a cached verdict counts only under the dates it was reached with.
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

	val defaultPolicy = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()

	/** A policy file with [xml], which is the default policy unless another is given. */
	fun policyFile(xml: String = defaultPolicy): File = File(tempdir(), "policy.xml").apply { writeText(xml) }

	/** The default policy with [from], its date entry for [digest], replaced by one of [days] from now, or by none. */
	fun dated(digest: String, days: Int?, from: String = "<Algo>$digest</Algo>"): String {
		val dates = defaultPolicy.indexOf("<AlgoExpirationDate")
		val entry = if (days == null) "<Algo>$digest</Algo>" else "<Algo Date=\"${inDays(days)}\">$digest</Algo>"
		defaultPolicy.drop(dates) shouldContain from
		return defaultPolicy.take(dates) + defaultPolicy.drop(dates).replace(from, entry)
	}

	val cryptographicConstraints = Regex("(?s)<Cryptographic Level=\"FAIL\">.*</Cryptographic>")

	/** A policy file that is the default policy with [constraints] as its algorithm constraints. */
	fun policyWith(constraints: String): File {
		defaultPolicy shouldContain cryptographicConstraints
		return policyFile(cryptographicConstraints.replace(defaultPolicy, Regex.escapeReplacement(constraints)))
	}

	/** Whether DSS's own checks refuse an algorithm of the archive timestamp today under the policy [file]. */
	fun dssRefuses(file: File): Boolean {
		val suite = AdESPolicy().cryptographicSuite(policyFile = file).shouldNotBeNull()
		val i18n = I18nProvider(Locale.ENGLISH)
		val position = MessageTag.ACCM_POS_TST_SIG
		return listOf(
			DigestAlgorithmCryptographicChecker(i18n, DigestAlgorithm.SHA512, Date(), position, suite),
			SignatureAlgorithmCryptographicChecker(
				i18n, SignatureAlgorithm.RSA_SHA256, "4096", Date(), position, suite,
			),
		).any { it.execute().conclusion.indication != Indication.PASSED }
	}

	/** This configuration, validating under the policy file at [path]. */
	fun ResolvedConfig.under(path: String?): ResolvedConfig = copy(
		validation = validation.copy(policyType = ValidationPolicyType.CUSTOM_FILE, customPolicyPath = path),
	)

	/** This configuration, validating under the policy [file]. */
	fun ResolvedConfig.under(file: File): ResolvedConfig = under(file.absolutePath)

	/** An archive timestamp as described on the class, with an [imprint] of that digest. */
	fun archiveTimestamp(imprint: DigestAlgorithm) = TimestampWrapper(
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
					digestMethod = imprint
				}
			)
		}
	)

	/**
	 * Have the validator find [signature] in a document from now on, or none when it is `null`, and an archive
	 * timestamp with an [imprint] of that digest.
	 */
	fun validatorFinds(signature: SignatureWrapper?, imprint: DigestAlgorithm = DigestAlgorithm.SHA512) {
		every { anyConstructed<PDFDocumentValidator>().validateDocument() } returns mockk {
			every { diagnosticData } returns mockk {
				every { signatures } returns listOfNotNull(signature)
				every { timestampList } returns listOf(archiveTimestamp(imprint))
				every { usedCertificates } returns emptyList()
			}
		}
	}

	/**
	 * A signature DSS reads at [format], whose certificate expired yesterday, with no revocation data for it and no
	 * timestamp of its own.
	 */
	fun signatureAt(format: SignatureLevel): SignatureWrapper = mockk {
		every { id } returns "S-1"
		every { signatureFormat } returns format
		every { isSignatureValid } returns true
		every { documentTimestamps } returns emptyList()
		every { signatureTimestamps } returns emptyList()
		every { signingCertificate } returns mockk {
			every { readableCertificateName } returns "Signer"
			every { notAfter } returns Date((Clock.System.now() - 1.days).toEpochMilliseconds())
			every { certificateRevocationData } returns emptyList()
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

	/** Run [block] and return the warnings the repository logged meanwhile. */
	suspend fun warningsLoggedDuring(block: suspend () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.repository.DssArchivingRepository") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			block()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == LogLevel.WARN }.map { it.formattedMessage }
	}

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
							algorithmRefused = days < 0,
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
			verify(exactly = 2) { anyConstructed<AdESPolicy>().cryptographicSuite(any(), any()) }

			val custom = policyFile()
			for (file in files) repo.assess(file, configWith().under(custom)).need shouldBe RenewalNeed.NOT_NEEDED
			verify(exactly = 1) { anyConstructed<AdESPolicy>().cryptographicSuite(any(), custom) }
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
		validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_B))
		repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.UNRECOVERABLE
		validatorFinds(signature = null)

		repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.UNRECOVERABLE
		repository(cache).assess(file, configWith(mapOf("SHA512" to inDays(400)))).need shouldBe
			RenewalNeed.NO_SIGNATURE
	}

	test("a verdict that a document can no longer be renewed is not kept when no newer revocation data could be sought") {
		val file = document("not-sought.pdf")
		val cache = newCache()
		validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_T))

		repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.UNRECOVERABLE
		cache.get(file.absolutePath).shouldBeNull()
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
						"\"profile\":null,\"profileRecorded\":true,\"untrustedTimestampsPassedOver\":true}}",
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
			every { anyConstructed<AdESPolicy>().cryptographicSuite(any(), any()) } returns null
			repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.NOT_NEEDED
			cache.get(file.absolutePath).shouldBeNull()
			validatorFinds(signature = null)
			repository(cache).assess(file, configWith()).need shouldBe RenewalNeed.NO_SIGNATURE
		} finally {
			unmockkConstructor(AdESPolicy::class)
		}
	}

	test("an earlier date in the custom policy file ages an algorithm out") {
		val file = document("custom-earlier.pdf")
		for (days in listOf(-30, 30)) {
			withClue("in $days days") {
				val config = configWith().under(policyFile(dated("SHA512", days)))
				repository(newCache()).assess(file, config) shouldBe RenewalAssessment.needed(
					RenewalReason.ALGORITHM_WEAKENING,
					Instant.parse("${inDays(days)}T00:00:00Z"),
					algorithmRefused = days < 0,
				)
			}
		}
		val cache = newCache()
		val config = configWith().under(policyFile(dated("SHA512", 400)))
		repository(cache).assess(file, config) shouldBe RenewalAssessment.notNeeded()
		cache.get(file.absolutePath).shouldNotBeNull().earliestRenewalAt shouldBe
			Instant.parse("${inDays(400)}T00:00:00Z")
	}

	test("a later date in the custom policy file, or none, puts nothing off") {
		val file = document("custom-later.pdf")
		validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA), DigestAlgorithm.SHA1)
		val expired = "<Algo Date=\"2012-08-01\">SHA1</Algo>"
		for (days in listOf(400, null)) {
			withClue("in $days days") {
				val config = configWith().under(policyFile(dated("SHA1", days, expired)))
				repository(newCache()).assess(file, config) shouldBe RenewalAssessment.needed(
					RenewalReason.ALGORITHM_WEAKENING,
					Instant.parse("2012-08-01T00:00:00Z"),
					algorithmRefused = true,
				)
			}
		}
	}

	test("the date overrides hold for the custom policy file as well") {
		val file = document("custom-overridden.pdf")
		val custom = policyFile(dated("SHA512", -30))
		val repo = repository(newCache())

		repo.assess(file, configWith(mapOf("SHA512" to inDays(400))).under(custom)).need shouldBe RenewalNeed.NOT_NEEDED
		repo.assess(file, configWith(mapOf("SHA256" to inDays(400))).under(custom)).need shouldBe RenewalNeed.NEEDED
		repo.assess(file, configWith(mapOf("SHA512" to inDays(30))).under(custom)).dueAt shouldBe
			Instant.parse("${inDays(30)}T00:00:00Z")
	}

	test("a date the custom policy file sets for timestamps alone counts") {
		val file = document("custom-timestamps.pdf")

		/** The default policy with a date 30 days ago for SHA-512 among the constraints of [element] alone. */
		fun datedFor(element: String): File {
			val section = defaultPolicy.indexOf("<$element>")
			val ending = Regex("<Cryptographic />(\\s*</BasicSignatureConstraints>)")
			val constraint = "<Cryptographic><AlgoExpirationDate Level=\"FAIL\" Format=\"yyyy-MM-dd\">" +
				"<Algo Date=\"${inDays(-30)}\">SHA512</Algo></AlgoExpirationDate></Cryptographic>"
			val changed = ending.replaceFirst(defaultPolicy.drop(section), Regex.escapeReplacement(constraint) + "$1")
			changed shouldContain constraint
			return policyFile(defaultPolicy.take(section) + changed)
		}

		repository(newCache()).assess(file, configWith().under(datedFor("Timestamp"))).need shouldBe RenewalNeed.NEEDED
		repository(newCache()).assess(file, configWith().under(datedFor("SignatureConstraints"))).need shouldBe
			RenewalNeed.NOT_NEEDED
	}

	test("a document is due where a check the custom policy file asks for refuses its timestamp, as in validation") {
		val file = document("custom-questions.pdf")
		val keys = "<AcceptableEncryptionAlgo><Algo>RSA</Algo></AcceptableEncryptionAlgo>"
		val digests = "<AcceptableDigestAlgo><Algo>SHA256</Algo><Algo>SHA512</Algo></AcceptableDigestAlgo>"
		val largeKeys = "<MiniPublicKeySize Level=\"FAIL\"><Algo Size=\"8192\">RSA</Algo></MiniPublicKeySize>"
		val limited = digests.replace("Algo><Algo>SHA256", "Algo Level=\"FAIL\"><Algo>SHA256")
		val dates = "<AlgoExpirationDate Level=\"FAIL\" Format=\"yyyy-MM-dd\"><Algo>SHA512</Algo></AlgoExpirationDate>"
		val policies = mapOf(
			"" to false,
			"<Cryptographic>$limited</Cryptographic>" to false,
			"<Cryptographic>${limited.replace("SHA512", "SHA384")}</Cryptographic>" to true,
			"<Cryptographic>${limited.replace("<Algo>SHA256</Algo>", "")}</Cryptographic>" to false,
			"<Cryptographic Level=\"FAIL\">$limited</Cryptographic>" to true,
			"<Cryptographic>$keys$largeKeys$digests</Cryptographic>" to true,
			"<Cryptographic>$keys${largeKeys.replace("8192", "4096")}$digests</Cryptographic>" to false,
			"<Cryptographic>$keys${largeKeys.replace(" Level=\"FAIL\"", "")}$digests</Cryptographic>" to false,
			"<Cryptographic>$keys${digests.replace("SHA512", "SHA384")}$dates</Cryptographic>" to true,
			"<Cryptographic>$keys$digests$dates</Cryptographic>" to false,
			"<Cryptographic>$dates</Cryptographic>" to true,
			"<Cryptographic Level=\"IGNORE\">$keys${digests.replace("SHA512", "SHA384")}</Cryptographic>" to false,
			"<Cryptographic>$keys${largeKeys.replace("FAIL", "IGNORE")}$digests</Cryptographic>" to false,
			"<Cryptographic>${dates.replace("FAIL", "IGNORE")}</Cryptographic>" to false,
			"<Cryptographic>${dates.replace(" Level=\"FAIL\"", "")}</Cryptographic>" to false,
		)
		for ((constraints, refused) in policies) {
			withClue(constraints.ifEmpty { "no algorithm constraints" }) {
				val custom = policyWith(constraints)
				val cache = newCache()

				dssRefuses(custom) shouldBe refused
				repository(cache).assess(file, configWith().under(custom)) shouldBe if (refused) {
					RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING, dueAt = null, algorithmRefused = true)
				} else {
					RenewalAssessment.notNeeded()
				}
				(cache.get(file.absolutePath) != null) shouldBe !refused
			}
		}
	}

	test("a date in the custom policy file counts only where the policy asks for it") {
		val file = document("custom-dates-unasked.pdf")
		val lists = "<AcceptableEncryptionAlgo><Algo>RSA</Algo></AcceptableEncryptionAlgo>" +
			"<AcceptableDigestAlgo><Algo>SHA256</Algo><Algo>SHA512</Algo></AcceptableDigestAlgo>"

		/** What the repository says under a policy that dates SHA-512 [days] from now, with [levels] for the dates. */
		suspend fun needWith(levels: String, days: Int): RenewalNeed {
			val dates = "<AlgoExpirationDate Format=\"yyyy-MM-dd\" UpdateDate=\"${inDays(-60)}\"$levels>" +
				"<Algo Date=\"${inDays(days)}\">SHA512</Algo></AlgoExpirationDate>"
			val custom = policyWith("<Cryptographic>$lists$dates</Cryptographic>")
			return repository(newCache()).assess(file, configWith().under(custom)).need
		}

		listOf(-90, -30, 30).map { needWith("", it) } shouldBe List(3) { RenewalNeed.NOT_NEEDED }
		listOf(-90, -30, 30).map { needWith(" Level=\"FAIL\"", it) } shouldBe List(3) { RenewalNeed.NEEDED }
		listOf(-90, -30, 30).map { needWith(" Level=\"IGNORE\"", it) } shouldBe List(3) { RenewalNeed.NEEDED }
		listOf(-90, -30, 30).map { needWith(" LevelAfterUpdate=\"FAIL\"", it) } shouldBe
			listOf(RenewalNeed.NOT_NEEDED, RenewalNeed.NEEDED, RenewalNeed.NEEDED)
	}

	test("an algorithm the configuration tells validation to ignore is due only once the check is asked again") {
		val file = document("custom-ignored.pdf")
		val custom = policyWith(
			"<Cryptographic><AlgoExpirationDate Level=\"FAIL\" Format=\"yyyy-MM-dd\"><Algo>SHA512</Algo>" +
				"</AlgoExpirationDate></Cryptographic>",
		)
		val cache = newCache()

		repository(cache).assess(file, configWith(level = AlgorithmConstraintLevel.IGNORE).under(custom)) shouldBe
			RenewalAssessment.notNeeded()
		cache.get(file.absolutePath).shouldNotBeNull()
		for (level in AlgorithmConstraintLevel.entries - AlgorithmConstraintLevel.IGNORE + null) {
			withClue(level) {
				repository(cache).assess(file, configWith(level = level).under(custom)) shouldBe
					RenewalAssessment.needed(
						RenewalReason.ALGORITHM_WEAKENING, dueAt = null, algorithmRefused = true,
					)
			}
		}
	}

	test("a refused algorithm leaves no deadline, whatever the certificate and the default policy say") {
		val file = document("custom-refused.pdf")
		val withoutSha512 = policyFile(defaultPolicy.replace("<Algo>SHA512</Algo>", ""))
		val refused = RenewalAssessment.needed(
			RenewalReason.ALGORITHM_WEAKENING, dueAt = null, algorithmRefused = true,
		)

		repository(newCache()).assess(file, configWith().under(withoutSha512)) shouldBe refused
		repository(newCache()).assess(file, configWith(mapOf("SHA256" to inDays(30))).under(withoutSha512)) shouldBe
			refused
		repository(newCache()).assess(file, configWith(mapOf("SHA256" to inDays(30)))) shouldBe
			RenewalAssessment.needed(
				RenewalReason.ALGORITHM_WEAKENING, Instant.parse("${inDays(30)}T00:00:00Z"),
			)
	}

	test("two configurations with the same dates and different policy files are each judged by their own file") {
		val file = document("custom-two-files.pdf")
		val lenient = configWith().under(policyFile())
		val strict = configWith().under(policyFile(dated("SHA512", -30)))
		val gone = configWith().under(File(tempdir(), "gone.xml"))
		val repo = repository(newCache())

		for (round in 1..2) {
			withClue("round $round") {
				repo.assess(file, lenient) shouldBe RenewalAssessment.notNeeded()
				repo.assess(file, strict).need shouldBe RenewalNeed.NEEDED
				repo.assess(file, gone).unreadPolicyFile shouldBe gone.validation.customPolicyPath
				repo.assess(file, configWith()) shouldBe RenewalAssessment.notNeeded()
			}
		}
	}

	test("the jobs of one run judge the same document by the policy files of their own profiles") {
		val dir = tempdir()
		val file = document("two-policies.pdf").copyTo(File(dir, "two-policies.pdf"))
		val policies = mapOf("strict" to policyFile(dated("SHA512", -30)), "lenient" to policyFile())
		val jobs = listOf("lenient", "strict", "lenient", "strict", null).mapIndexed { index, profile ->
			RenewalJob(
				name = "job$index", globs = listOf(dir.absolutePath.replace('\\', '/') + "/*.pdf"), profile = profile,
			)
		}
		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.loadConfig() } returns AppConfig(
			global = GlobalConfig(validation = constraints(rsaDates)),
			profiles = policies.mapValues { (name, policy) ->
				ProfileConfig(
					name = name,
					validation = ValidationConfig(
						policyType = ValidationPolicyType.CUSTOM_FILE, customPolicyPath = policy.absolutePath,
					),
				)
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
			file to RenewFileStatus.Status.SKIPPED,
		)
	}

	test("a custom policy file that cannot be read leaves renewal to the default policy, and nothing is cached") {
		val files = listOf(document("custom-unreadable.pdf"), document("custom-unreadable-too.pdf"))
		val badFormat = defaultPolicy.replace("Format=\"yyyy-MM-dd\"", "Format=\"bogus\"")
		badFormat shouldNotBe defaultPolicy
		val unreadable = mapOf(
			"missing" to File(tempdir(), "gone.xml").absolutePath,
			"a folder" to tempdir().absolutePath,
			"no path" to null,
			"no valid path" to "policy\u0000.xml",
			"no policy" to policyFile("<NotAPolicy/>").absolutePath,
			"a date format DSS cannot use" to policyFile(badFormat).absolutePath,
		)
		for ((what, path) in unreadable) {
			withClue(what) {
				val cache = newCache()
				val repo = repository(cache)
				val config = configWith().under(path)
				val logged = warningsLoggedDuring {
					for (file in files) {
						validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA))
						repo.assess(file, config) shouldBe
							RenewalAssessment.notNeeded().copy(unreadPolicyFile = path.orEmpty())
						cache.get(file.absolutePath).shouldBeNull()
						validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA), DigestAlgorithm.SHA1)
						val due = repo.assess(file, config)
						due.reason shouldBe RenewalReason.ALGORITHM_WEAKENING
						due.unreadPolicyFile shouldBe path.orEmpty()
					}
				}
				logged.single() shouldContain "The custom validation policy file '${path.orEmpty()}' cannot be read"
			}
		}
	}

	test("a date format DSS cannot use in the custom policy file stops no renewal without date overrides either") {
		val file = document("custom-format.pdf")
		validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA), DigestAlgorithm.SHA1)
		val custom = policyFile(defaultPolicy.replace("Format=\"yyyy-MM-dd\"", "Format=\"bogus\""))
		val config = ResolvedConfig.resolve(global = GlobalConfig(), profile = null, operationOverrides = null)
			.shouldBeRight().under(custom)

		val logged = warningsLoggedDuring {
			repository(newCache()).assess(file, config).reason shouldBe RenewalReason.ALGORITHM_WEAKENING
		}

		logged.single() shouldContain "The custom validation policy file '${custom.absolutePath}' cannot be read"
	}

	test("a cached verdict is judged again once a date in the custom policy file changed, or the file is another") {
		val file = document("custom-cached.pdf")
		val custom = policyFile(dated("SHA512", 400))
		val before = configWith().under(custom)

		/** The verdict under [config] in the run after one that found the document not due under the first dates. */
		suspend fun nextRun(config: ResolvedConfig, change: () -> Unit = {}): RenewalNeed {
			val cache = newCache()
			custom.writeText(dated("SHA512", 400))
			validatorFinds(signatureAt(SignatureLevel.PAdES_BASELINE_LTA))
			repository(cache).assess(file, before) shouldBe RenewalAssessment.notNeeded()
			change()
			validatorFinds(signature = null)
			return repository(cache).assess(file, config).need
		}

		nextRun(before) shouldBe RenewalNeed.NOT_NEEDED
		nextRun(configWith().under(policyFile(dated("SHA512", 400)))) shouldBe RenewalNeed.NOT_NEEDED
		listOf(
			nextRun(before) { custom.writeText(dated("SHA512", 399)) },
			nextRun(before) { custom.writeText(defaultPolicy) },
			nextRun(before) { custom.writeText(dated("SHA512", 400).replace("graphic Level=\"FAIL\"", "graphic")) },
			nextRun(before) { custom.delete() },
			nextRun(configWith()),
		) shouldBe List(5) { RenewalNeed.NO_SIGNATURE }
	}

	test("a custom policy file counts only while the configuration selects it") {
		val file = document("custom-not-selected.pdf")
		val config = configWith().under(policyFile(dated("SHA512", -30)))
		val unselected = config.copy(
			validation = config.validation.copy(policyType = ValidationPolicyType.DEFAULT_ETSI),
		)

		repository(newCache()).assess(file, unselected).need shouldBe RenewalNeed.NOT_NEEDED
	}
})
