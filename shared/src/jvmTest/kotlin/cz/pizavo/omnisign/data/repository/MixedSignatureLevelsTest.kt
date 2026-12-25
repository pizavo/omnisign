package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.data.service.FileRenewalLock
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.security.KeyStore
import java.util.Date
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel

/**
 * Verifies that a document whose signatures have different levels, as when one person archives a contract and
 * the next one signs it, can be signed again, extended and renewed: afterwards every signature has at least the
 * level asked for, none has lost its own, and each of them validates.
 *
 * DSS refuses to add a timestamp or revocation data as soon as one signature is above the level asked for,
 * whatever the others lack. Only an extension that every signature is above is refused, before the timestamp
 * server is asked for anything.
 *
 * Renewal goes by the signatures that still lack something. One that is archived holds what the step brings, so
 * neither the end of its signing certificate nor revocation data that is doubted or older than its signature
 * keeps a later signature from being archived.
 *
 * The signers share one authority, so the CRL that a signature at B-LT brought into the document serves the later
 * ones too. Where a step to B-LT has to add a timestamp first, that timestamp covers the CRL, and every signature
 * is then at B-LTA, above the level asked for.
 */
class MixedSignatureLevelsTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	val scene = LoopbackSigning(tempdir())
	afterSpec { scene.close() }

	/** The signers of a document in the order they sign it, which is that of their names too. */
	val signers = listOf("A First", "B Second", "C Third").map { scene.signer(it) }

	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** [config] with which an expired certificate signs too, so that no spec has to wait until one expires. */
	val lenient = ResolvedConfig
		.resolve(scene.global(validation = ValidationConfig(allowExpiredCertificate = true)), null, null)
		.shouldBeRight()

	/** An authority of timestamps beside that of the timestamp server of [scene], which every store trusts too. */
	val otherAuthority = scene.authority("OmniSign Other Timestamp CA")

	/** [lenient] with a timestamp server that [otherAuthority] issued the certificate of. */
	val withOtherServer = ResolvedConfig.resolve(
		scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
			.copy(timestampServer = TimestampServerConfig(url = scene.tsaOf(otherAuthority, "/other.crl").url)),
		null, null,
	).shouldBeRight()

	/** A time before the CRLs were issued, so that they say something of a signature timestamped then. */
	val beforeCrls = scene.crlsIssued - 30.minutes

	/** A time after the CRLs were issued, at which an archive timestamp can seal them. */
	val afterCrls = scene.crlsIssued + 15.minutes

	/**
	 * A signer whose certificate was valid at [beforeCrls] and has expired since, [later] than the CRLs were issued,
	 * which count for it only when that is no negative time.
	 */
	fun expired(commonName: String, later: Duration = 30.minutes): TestPki.Leaf =
		scene.signer(commonName, validTo = Date((scene.crlsIssued + later).toEpochMilliseconds()))

	/** The end of the validity of [signer]'s certificate. */
	fun endOf(signer: TestPki.Leaf): Instant = signer.certificate.notAfter.toKotlinInstant()

	/** A store that trusts the authority of the signers for them, and those of the timestamp servers for timestamps. */
	suspend fun authorities(): TrustStore = scene.trusting(scene.signerCa).also { store ->
		listOf(scene.timestampCa, otherAuthority.certificate).forEach {
			store.add(TrustScope.Global, it.encoded, TrustedCertificateType.TSA).shouldBeRight()
		}
	}

	/** What [signer] signing [document] at [level] gives under the configuration [under]. */
	suspend fun sign(
		document: ByteArray,
		signer: TestPki.Leaf,
		level: SignatureLevel,
		under: ResolvedConfig = config,
	): SigningResult =
		scene.signing(signer, authorities())
			.signDocument(scene.parameters(signer, level, document, under))
			.shouldBeRight()

	/** What the extension of [document] to [level] gives under the configuration [under]. */
	suspend fun extend(
		document: ByteArray,
		level: SignatureLevel,
		under: ResolvedConfig = config,
	): OperationResult<ArchivingResult> =
		scene.archiving(authorities()).extendDocument(ArchivingParameters(document, "contract.pdf", level, under))

	/**
	 * A document that the first [signers] have signed one after the other, extended until their signatures have
	 * [levels].
	 */
	suspend fun signedAt(levels: List<SignatureLevel>): ByteArray =
		levels.foldIndexed(scene.plainPdf()) { index, document, level ->
			sign(document, signers[index], level).outputBytes
		}

	/**
	 * [document] signed by [signer] at [level], also with an expired certificate, its timestamps stating [times] in
	 * the order they are asked for, all of which have to be.
	 */
	suspend fun signedThen(
		signer: TestPki.Leaf,
		level: SignatureLevel,
		vararg times: Instant,
		document: ByteArray = scene.plainPdf(),
	): ByteArray {
		scene.timestampTimes += times
		return sign(document, signer, level, lenient).outputBytes.also { scene.timestampTimes.shouldBeEmpty() }
	}

	/**
	 * A document that [signer] signed at [beforeCrls], as the signature states too, and that was archived at
	 * [afterCrls] by the timestamp server of the configuration [archiving]. OmniSign signs at the time it is asked,
	 * so DSS makes this signature.
	 */
	suspend fun archivedInTime(signer: TestPki.Leaf, archiving: ResolvedConfig = lenient): ByteArray {
		val service = PAdESService(CommonCertificateVerifier(true).apply { alertOnExpiredCertificate = null })
			.apply { setPdfObjFactory(PdfBoxNativeObjectFactory()) }
		val document = InMemoryDocument(scene.plainPdf())
		val password = KeyStore.PasswordProtection("test1234".toCharArray())
		val signed = Pkcs12SignatureToken(signer.p12, password).use { token ->
			val key = token.keys.single()
			val parameters = PAdESSignatureParameters().apply {
				bLevel().signingDate = Date(beforeCrls.toEpochMilliseconds())
				signatureLevel = DssSignatureLevel.PAdES_BASELINE_B
				signingCertificate = key.certificate
				certificateChain = key.certificateChain.toList()
			}
			val signature = token.sign(service.getDataToSign(document, parameters), parameters.signatureAlgorithm, key)
			service.signDocument(document, parameters, signature).openStream().use { it.readBytes() }
		}
		scene.timestampTimes += listOf(beforeCrls, afterCrls)
		val withRevocationData = extend(signed, PADES_BASELINE_LT, lenient).shouldBeRight().outputBytes
		return extend(withRevocationData, PADES_BASELINE_LTA, archiving).shouldBeRight().outputBytes
			.also { scene.timestampTimes.shouldBeEmpty() }
	}

	/**
	 * A document archived with two signatures, the later one by [signer], whose certificate expired before the CRLs
	 * were issued. The document holds the CRL for the sake of the first signer. It names the issuer of both, but
	 * says nothing that counts for [signer].
	 */
	suspend fun archivedWithDoubt(signer: TestPki.Leaf): ByteArray {
		val archived = signedThen(
			signer, PADES_BASELINE_LTA, beforeCrls, beforeCrls, afterCrls,
			document = signedAt(listOf(PADES_BASELINE_B)),
		)
		val inspected = scene.archiving(authorities()).getDocumentTimestampInfo(archived, config).shouldBeRight()
		inspected.level shouldBe PADES_BASELINE_LTA
		inspected.ltMaterialUsable.shouldBeFalse()
		return archived
	}

	/** A file that holds [document]. */
	fun fileWith(document: ByteArray): File = File(tempdir(), "contract.pdf").apply { writeBytes(document) }

	/** What the renewal check finds that [document] needs. */
	suspend fun assess(document: ByteArray): RenewalAssessment =
		scene.archiving(authorities())
			.needsArchivalRenewal(fileWith(document).absolutePath, resolvedConfig = config)
			.shouldBeRight()

	/** The renewal of the document in [file] by a job that has no other. */
	suspend fun renewalOf(file: File): RenewBatchUseCase {
		val directory = tempdir()
		val job = RenewalJob("archive", listOf(literalRenewalGlob(file.absolutePath)))
		val configured = AppConfig(global = scene.global(), renewalJobs = mapOf(job.name to job))
		val configuration = mockk<ConfigRepository>()
		coEvery { configuration.getCurrentConfig() } returns configured
		coEvery { configuration.loadConfig() } returns configured.right()
		val repository = scene.archiving(authorities(), configuration = configuration)
		return RenewBatchUseCase(
			CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
			FileRenewalLock(File(directory, "renewal.lock").toPath()),
			FileRenewalRunRecordStore(File(directory, "renewal-run.json").toPath()),
		)
	}

	/** The level of each signature of [document] in the order of [signers], once every one of them validates. */
	suspend fun validLevelsOf(document: ByteArray): List<SignatureLevel> {
		val report = DssValidationRepository(
			scene.factory, authorities(), DssWarningSanitizer(), DocumentInputErrorDetector(),
		).validateDocument(ValidationParameters(document, "contract.pdf", resolvedConfig = config)).shouldBeRight()

		report.signatures.forAll { it.indication shouldBe ValidationIndication.TOTAL_PASSED }
		report.signatures.flatMap { it.errors }.shouldBeEmpty()
		report.overallResult shouldBe ValidationResult.VALID
		return report.signatures.sortedBy { it.signedBy }.map { signature ->
			SignatureLevel.entries.single {
				it.name.replace("PADES_", "PAdES_").replace('_', '-') == signature.signatureLevel
			}
		}
	}

	/**
	 * Check that the signatures of [document] have [levels], each at least the level [asked] for and none below what
	 * [before] says it was.
	 */
	suspend fun checkLevels(
		document: ByteArray,
		before: List<SignatureLevel>,
		asked: SignatureLevel,
		levels: List<SignatureLevel>,
	) {
		validLevelsOf(document) shouldBe levels
		levels.forAll { it shouldBeGreaterThanOrEqualTo asked }
		before.zip(levels).forAll { (was, level) -> level shouldBeGreaterThanOrEqualTo was }
	}

	listOf(
		Triple(listOf(PADES_BASELINE_LTA), PADES_BASELINE_T, listOf(PADES_BASELINE_LTA, PADES_BASELINE_T)),
		Triple(listOf(PADES_BASELINE_LTA), PADES_BASELINE_LT, listOf(PADES_BASELINE_LTA, PADES_BASELINE_LT)),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B), PADES_BASELINE_LT, List(3) { PADES_BASELINE_LTA }),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B), PADES_BASELINE_LTA, List(3) { PADES_BASELINE_LTA }),
		Triple(listOf(PADES_BASELINE_LT, PADES_BASELINE_B), PADES_BASELINE_LT, List(3) { PADES_BASELINE_LTA }),
		Triple(listOf(PADES_BASELINE_LT, PADES_BASELINE_B), PADES_BASELINE_LTA, List(3) { PADES_BASELINE_LTA }),
	).forEach { (before, asked, after) ->
		test("a document with signatures at $before can be signed at $asked") {
			val signed = sign(signedAt(before), signers[before.size], asked)

			signed.signatureLevel shouldBe after.last().name
			checkLevels(signed.outputBytes, before, asked, after)
		}
	}

	listOf(
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B), PADES_BASELINE_T, PADES_BASELINE_T),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B), PADES_BASELINE_LT, PADES_BASELINE_LTA),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B), PADES_BASELINE_LTA, PADES_BASELINE_LTA),
		Triple(listOf(PADES_BASELINE_LT, PADES_BASELINE_B), PADES_BASELINE_T, PADES_BASELINE_T),
		Triple(listOf(PADES_BASELINE_LT, PADES_BASELINE_B), PADES_BASELINE_LT, PADES_BASELINE_LTA),
		Triple(listOf(PADES_BASELINE_LT, PADES_BASELINE_B), PADES_BASELINE_LTA, PADES_BASELINE_LTA),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_T), PADES_BASELINE_T, PADES_BASELINE_T),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_T), PADES_BASELINE_LT, PADES_BASELINE_LT),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_T), PADES_BASELINE_LTA, PADES_BASELINE_LTA),
		Triple(listOf(PADES_BASELINE_LTA, PADES_BASELINE_LT), PADES_BASELINE_LT, PADES_BASELINE_LT),
	).forEach { (before, asked, lastAfter) ->
		test("a document with signatures at $before is extended to $asked as a whole") {
			val extended = extend(signedAt(before), asked).shouldBeRight()

			extended.newSignatureLevel shouldBe lastAfter.name
			extended.fallsShortOf(asked).shouldBeFalse()
			checkLevels(extended.outputBytes, before, asked, listOf(PADES_BASELINE_LTA, lastAfter))
		}
	}

	listOf(
		listOf(PADES_BASELINE_LTA) to PADES_BASELINE_LT,
		listOf(PADES_BASELINE_LTA) to PADES_BASELINE_T,
		listOf(PADES_BASELINE_LT) to PADES_BASELINE_T,
		listOf(PADES_BASELINE_LTA, PADES_BASELINE_LT) to PADES_BASELINE_T,
	).forEach { (levels, asked) ->
		test("a document with signatures at $levels is not extended to $asked, which would add nothing") {
			val document = signedAt(levels)
			val requested = scene.tsa.requestedDigests.size

			val refusal = extend(document, asked).shouldBeLeft()

			refusal shouldBe ArchivingError.signaturesAboveTarget()
			scene.tsa.requestedDigests.size shouldBe requested
		}
	}

	test("an extension to B-T that would lower an archived signature is refused, while B-LT and B-LTA keep it") {
		val document = sign(archivedInTime(signers[0], withOtherServer), signers[1], PADES_BASELINE_B).outputBytes
		validLevelsOf(document) shouldBe listOf(PADES_BASELINE_LTA, PADES_BASELINE_B)

		extend(document, PADES_BASELINE_T).shouldBeLeft() shouldBe ArchivingError.longTermDataLost()

		listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { asked ->
			val extended = extend(document, asked).shouldBeRight()
			extended.fallsShortOf(asked).shouldBeFalse()
			validLevelsOf(extended.outputBytes) shouldBe List(2) { PADES_BASELINE_LTA }
		}
	}

	test("signing at B-T over the archive timestamp of another server lowers no signature, nor does the next step") {
		val document = archivedInTime(signers[0], withOtherServer)

		val signed = sign(document, signers[1], PADES_BASELINE_T).outputBytes
		val inspected = scene.archiving(authorities()).getDocumentTimestampInfo(signed, config).shouldBeRight()

		validLevelsOf(signed) shouldBe listOf(PADES_BASELINE_LTA, PADES_BASELINE_T)
		inspected.level shouldBe PADES_BASELINE_T
		extend(signed, PADES_BASELINE_T).shouldBeLeft() shouldBe ArchivingError.longTermDataLost()
		validLevelsOf(extend(signed, PADES_BASELINE_LTA).shouldBeRight().outputBytes) shouldBe List(2) { PADES_BASELINE_LTA }
	}

	test("a document with an archived and an unarchived signature is inspected at the level of the lower one") {
		val document = signedAt(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B))

		val inspected = scene.archiving(authorities()).getDocumentTimestampInfo(document, config).shouldBeRight()

		inspected.level shouldBe PADES_BASELINE_B
		inspected.hasDocumentTimestamp.shouldBeTrue()
		inspected.containsLtData.shouldBeFalse()
	}

	test("one renewal run archives a document whose later signature is not archived, and the next finds nothing due") {
		val file = fileWith(signedAt(listOf(PADES_BASELINE_LTA, PADES_BASELINE_B)))
		val run = renewalOf(file)

		val first = run().shouldNotBeNull()
		val archived = file.readBytes()
		val second = run().shouldNotBeNull()

		listOf(first.renewed, first.errors, first.skipped) shouldBe listOf(1, 0, 0)
		validLevelsOf(archived) shouldBe listOf(PADES_BASELINE_LTA, PADES_BASELINE_LTA)
		listOf(second.renewed, second.errors, second.skipped) shouldBe listOf(0, 0, 1)
		file.readBytes() shouldBe archived
	}

	listOf(PADES_BASELINE_B, PADES_BASELINE_T).forEach { level ->
		test("an archived signature whose certificate has expired sets no deadline for a later one at $level") {
			val archived = archivedInTime(expired("A Expired"))

			assess(sign(archived, signers[1], level).outputBytes) shouldBe
				RenewalAssessment.needed(RenewalReason.BELOW_LT, endOf(signers[1]), deadlineIsFinal = true)
		}
	}

	test("a renewal run archives a document whose archived signer's certificate has expired, for the later one") {
		val archived = archivedInTime(expired("A Expired"))
		val file = fileWith(sign(archived, signers[1], PADES_BASELINE_B).outputBytes)

		val result = renewalOf(file)().shouldNotBeNull()

		listOf(result.renewed, result.errors, result.unrecoverable) shouldBe listOf(1, 0, 0)
		validLevelsOf(file.readBytes()) shouldBe listOf(PADES_BASELINE_LTA, PADES_BASELINE_LTA)
	}

	test("a later signature whose certificate expired before it was archived is lost, and its document with it") {
		val late = expired("B Expired")
		val document = signedThen(late, PADES_BASELINE_B, document = signedAt(listOf(PADES_BASELINE_LTA)))

		assess(document) shouldBe RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(late))
	}

	test("the order of the signatures does not matter to which of them sets the deadline") {
		/** A document [first] signed, whose revocation status cannot be had, and [second] then archived. */
		suspend fun archivedAfter(first: TestPki.Leaf, second: TestPki.Leaf): ByteArray =
			signedThen(
				second, PADES_BASELINE_LTA, beforeCrls, beforeCrls, afterCrls,
				document = signedThen(first, PADES_BASELINE_B),
			)

		val unpublished = scene.signer("A Unpublished", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority)
		val lost = scene.signer(
			"A Lost", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority,
			validTo = Date(afterCrls.toEpochMilliseconds()),
		)

		assess(archivedAfter(unpublished, expired("B Expired"))) shouldBe
			RenewalAssessment.needed(RenewalReason.BELOW_LT, endOf(unpublished), deadlineIsFinal = true)
		assess(archivedAfter(lost, signers[1])) shouldBe
			RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(lost))
	}

	test("revocation data of an archived signature that is doubted or old asks for no refresh of a later one") {
		val doubted = archivedWithDoubt(expired("Expired Before The CRLs", later = -10.minutes))
		val old = signedThen(signers[0], PADES_BASELINE_LTA)

		listOf(doubted, old).forAll { archived ->
			val document = signedThen(signers[1], PADES_BASELINE_LT, beforeCrls, document = archived)

			assess(document).reason shouldBe RenewalReason.LT_NOT_SEALED
		}
	}

	test("revocation data of a signature at B-LT that is doubted or old is refreshed beside an archived one") {
		val archived = archivedWithDoubt(expired("Expired First", later = -20.minutes))
		val doubted = expired("Expired Second", later = -10.minutes)

		assess(signedThen(doubted, PADES_BASELINE_LT, beforeCrls, document = archived)) shouldBe
			RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, endOf(doubted), deadlineIsFinal = true)
		assess(signedThen(signers[1], PADES_BASELINE_LT, document = archived)).reason shouldBe
			RenewalReason.LT_REFRESH_NEEDED
	}

	test("a verdict cached by a version that recorded no algorithm dates is not replayed for such a document") {
		val lost = fileWith(
			signedThen(expired("B Expired"), PADES_BASELINE_B, document = signedAt(listOf(PADES_BASELINE_LTA))),
		)
		val renewable = fileWith(sign(archivedInTime(expired("A Expired")), signers[1], PADES_BASELINE_B).outputBytes)
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
		val repository = scene.archiving(authorities(), cache)

		/** What the renewal check finds that the document in [file] needs, while the cache holds what it does. */
		suspend fun needOf(file: File): RenewalNeed =
			repository.needsArchivalRenewal(file.absolutePath, resolvedConfig = config).shouldBeRight().need

		needOf(lost) shouldBe RenewalNeed.UNRECOVERABLE
		val verdict = cache.get(lost.absolutePath).shouldNotBeNull()
			.copy(sizeBytes = renewable.length(), lastModifiedMillis = renewable.lastModified())

		cache.put(renewable.absolutePath, verdict)
		needOf(renewable) shouldBe RenewalNeed.UNRECOVERABLE
		cache.put(renewable.absolutePath, verdict.copy(algorithmDates = null))
		needOf(renewable) shouldBe RenewalNeed.NEEDED
	}
})
