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
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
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
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.mockk
import org.apache.pdfbox.cos.COSName
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.esf.OtherHashAlgAndValue
import org.bouncycastle.asn1.esf.SignaturePolicyId
import org.bouncycastle.asn1.ess.ESSCertIDv2
import org.bouncycastle.asn1.ess.SigningCertificateV2
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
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
 * keeps a later signature from being archived. One that is lost, as its certificate expired before revocation data
 * that counts for it came into the document and none can be had any more, keeps nothing from the others either.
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

	/** An authority of signers beside that of [signers], whose CRLs a spec publishes itself. */
	val otherSigners = scene.authority("OmniSign Other Signer CA")

	/** A signer whose certificate every store trusts itself, so that no revocation data is needed for it. */
	val pinned = scene.signer(
		"A Pinned", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority,
		validTo = Date((scene.crlsIssued + 30.minutes).toEpochMilliseconds()),
	)

	/** [lenient] with a timestamp server that [otherAuthority] issued the certificate of. */
	val withOtherServer = ResolvedConfig.resolve(
		scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
			.copy(timestampServer = TimestampServerConfig(url = scene.tsaOf(otherAuthority, "/other.crl").url)),
		null, null,
	).shouldBeRight()

	/** [lenient] with a timestamp server whose certificate ends within the renewal buffer, so its seals are due. */
	val withShortServer = ResolvedConfig.resolve(
		scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
			.copy(timestampServer = TimestampServerConfig(url = scene.tsaOf(otherAuthority, "/short.crl", 30).url)),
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

	/** A signer whose certificate was valid at [beforeCrls] and for whom no revocation data counts any more. */
	fun late(commonName: String): TestPki.Leaf = expired(commonName, later = (-10).minutes)

	/** The end of the validity of [signer]'s certificate. */
	fun endOf(signer: TestPki.Leaf): Instant = signer.certificate.notAfter.toKotlinInstant()

	/**
	 * A store that trusts the authorities of the signers for them, those of the timestamp servers for timestamps, and
	 * the certificate of [pinned].
	 */
	suspend fun authorities(): TrustStore = scene.trusting(scene.signerCa, otherSigners.certificate).also { store ->
		store.add(TrustScope.Global, pinned.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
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
	 * the order they are asked for, all of which have to be. They come from the server of the configuration [under].
	 */
	suspend fun signedThen(
		signer: TestPki.Leaf,
		level: SignatureLevel,
		vararg times: Instant,
		document: ByteArray = scene.plainPdf(),
		under: ResolvedConfig = lenient,
	): ByteArray {
		scene.timestampTimes += times
		return sign(document, signer, level, under).outputBytes.also { scene.timestampTimes.shouldBeEmpty() }
	}

	/**
	 * A document that [signer] signed at [beforeCrls], as the signature and its timestamp state too. OmniSign signs
	 * at the time it is asked, so DSS makes this signature.
	 */
	suspend fun timestampedInTime(signer: TestPki.Leaf, by: ResolvedConfig = lenient): ByteArray {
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
		scene.timestampTimes += beforeCrls
		return extend(signed, PADES_BASELINE_T, by).shouldBeRight().outputBytes
			.also { scene.timestampTimes.shouldBeEmpty() }
	}

	/**
	 * A document that [signer] signed at [beforeCrls] ([timestampedInTime]) and that was archived at [afterCrls] by
	 * the timestamp server of the configuration [archiving].
	 */
	suspend fun archivedInTime(signer: TestPki.Leaf, archiving: ResolvedConfig = lenient): ByteArray {
		val withRevocationData =
			extend(timestampedInTime(signer), PADES_BASELINE_LT, lenient).shouldBeRight().outputBytes
		scene.timestampTimes += afterCrls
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

	/**
	 * [document] signed by [signer] and brought to the level [kind] names, a PAdES baseline one or the highest of
	 * plain PKCS#7 signatures. Its timestamps state [beforeCrls], and [afterCrls] when they seal revocation data, so
	 * that this counts for [signer] as far as the certificate allows. When [document] has a signature without a
	 * timestamp ([untimed]), a step above B-T asks for one more.
	 */
	suspend fun signedAs(kind: String, signer: TestPki.Leaf, document: ByteArray, untimed: Boolean): ByteArray {
		val seals = kind == "B-LTA" || kind == "PKCS7-LTA"
		scene.timestampTimes.clear()
		if (kind != "B-B") scene.timestampTimes += beforeCrls
		if (untimed && (kind == "B-LT" || kind == "B-LTA")) scene.timestampTimes += beforeCrls
		if (seals) scene.timestampTimes += afterCrls
		val levels = mapOf(
			"B-B" to PADES_BASELINE_B, "B-T" to PADES_BASELINE_T,
			"B-LT" to PADES_BASELINE_LT, "B-LTA" to PADES_BASELINE_LTA,
		)
		val made = levels[kind]?.let { sign(document, signer, it, lenient).outputBytes }
			?: extend(pdfSignedAsPkcs7(signer, scene.signerCa, document), PADES_BASELINE_LTA, lenient)
				.shouldBeRight()
				.outputBytes
		scene.timestampTimes.clear()
		return made
	}

	/** A file that holds [document]. */
	fun fileWith(document: ByteArray): File = File(tempdir(), "contract.pdf").apply { writeBytes(document) }

	/** What the renewal check, with [cache] if it has one, finds that [document] needs under [under]. */
	suspend fun assess(
		document: File,
		under: ResolvedConfig = config,
		cache: RenewalCheckCache? = null,
	): RenewalAssessment {
		val trust = authorities()
		val repository = if (cache == null) scene.archiving(trust) else scene.archiving(trust, cache)
		return repository.needsArchivalRenewal(document.absolutePath, resolvedConfig = under).shouldBeRight()
	}

	/** What the renewal check finds that [document] needs, without the identifiers DSS gives its signatures. */
	suspend fun assess(document: ByteArray): RenewalAssessment =
		assess(fileWith(document)).copy(signaturesBelowLt = emptySet())

	/** The signers of the lost signatures among what the check found, each with the end of the certificate. */
	fun RenewalAssessment.lost(): List<Pair<String?, Instant>> = lostSignatures.map { it.signer to it.expiredAt }

	/**
	 * The renewal of the document in [file] by a job that has no other, and that brings up documents below B-LT
	 * only if it [promotes] them. The configuration checks certificates as [validation] says.
	 */
	suspend fun renewalOf(
		file: File,
		promotes: Boolean = true,
		validation: ValidationConfig = ValidationConfig(),
	): RenewBatchUseCase {
		val directory = tempdir()
		val job = RenewalJob("archive", listOf(literalRenewalGlob(file.absolutePath)), promoteBelowLt = promotes)
		val configured = AppConfig(global = scene.global(validation = validation), renewalJobs = mapOf(job.name to job))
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

	/** What validation says of [document]. */
	suspend fun validated(document: ByteArray): ValidationReport =
		DssValidationRepository(scene.factory, authorities(), DssWarningSanitizer(), DocumentInputErrorDetector())
			.validateDocument(ValidationParameters(document, "contract.pdf", resolvedConfig = config))
			.shouldBeRight()

	/** The level of each signature of [report] in the order of the names of their signers. */
	fun levelsOf(report: ValidationReport): List<SignatureLevel> =
		report.signatures.sortedBy { it.signedBy }.map { signature ->
			SignatureLevel.entries.single {
				it.name.replace("PADES_", "PAdES_").replace('_', '-') == signature.signatureLevel
			}
		}

	/** The level of each signature of [document] in the order of [signers], once every one of them validates. */
	suspend fun validLevelsOf(document: ByteArray): List<SignatureLevel> {
		val report = validated(document)

		report.signatures.forAll { it.indication shouldBe ValidationIndication.TOTAL_PASSED }
		report.signatures.flatMap { it.errors }.shouldBeEmpty()
		report.overallResult shouldBe ValidationResult.VALID
		return levelsOf(report)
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
		validLevelsOf(extend(signed, PADES_BASELINE_LTA).shouldBeRight().outputBytes) shouldBe
			List(2) { PADES_BASELINE_LTA }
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

	test("an archived signature whose certificate has expired sets no deadline for a later one") {
		val archived = archivedInTime(expired("A Expired"))

		assess(sign(archived, signers[1], PADES_BASELINE_B).outputBytes) shouldBe
			RenewalAssessment.needed(RenewalReason.BELOW_LT, endOf(signers[1]), deadlineIsFinal = true)
	}

	test("a later signature that is timestamped, and that the CRL in the document counts for, has no final deadline") {
		val archived = archivedInTime(signers[0])

		assess(sign(archived, signers[1], PADES_BASELINE_T).outputBytes) shouldBe
			RenewalAssessment.needed(RenewalReason.BELOW_LT)
	}

	test("a renewal run archives a document whose archived signer's certificate has expired, for the later one") {
		val archived = archivedInTime(expired("A Expired"))
		val file = fileWith(sign(archived, signers[1], PADES_BASELINE_B).outputBytes)

		val result = renewalOf(file)().shouldNotBeNull()

		listOf(result.renewed, result.errors, result.unrecoverable) shouldBe listOf(1, 0, 0)
		validLevelsOf(file.readBytes()) shouldBe listOf(PADES_BASELINE_LTA, PADES_BASELINE_LTA)
	}

	test("a lost signature is set aside, and its document is judged by the others as if it were not there") {
		val lost = late("B Lost")
		listOf(
			archivedInTime(signers[0]) to null,
			archivedInTime(signers[0], withShortServer) to RenewalReason.TIMESTAMP_EXPIRING,
			signedThen(signers[0], PADES_BASELINE_LT, beforeCrls) to RenewalReason.LT_NOT_SEALED,
			signedThen(signers[0], PADES_BASELINE_LT) to RenewalReason.LT_REFRESH_NEEDED,
			signedThen(signers[0], PADES_BASELINE_T) to RenewalReason.BELOW_LT,
		).forAll { (document, reason) ->
			val judged = assess(signedThen(lost, PADES_BASELINE_T, beforeCrls, document = document))

			judged.reason shouldBe reason
			judged.lost() shouldBe listOf("B Lost" to endOf(lost))
			judged.copy(lostSignatures = emptyList()) shouldBe assess(document)
		}
	}

	test("a renewal run renews the archive timestamp due beside a lost signature, and names that one once") {
		val document = signedThen(
			late("B Lost"), PADES_BASELINE_T, beforeCrls, document = archivedInTime(signers[0], withShortServer),
		)
		listOf(true, false).forAll { promotes ->
			val file = fileWith(document)
			val run = renewalOf(file, promotes)

			val first = run().shouldNotBeNull()
			val renewed = file.readBytes()
			val second = run().shouldNotBeNull()

			listOf(first.renewed, first.errors, first.unrecoverable) shouldBe listOf(1, 0, 0)
			first.jobs.single().newlyLostSignatures shouldBe 1
			first.jobs.single().files.single().warnings.first() shouldContain "contract.pdf: the signature of B Lost"
			validated(renewed).signatures.associate { it.signedBy to it.indication }["A First"] shouldBe
				ValidationIndication.TOTAL_PASSED
			listOf(second.renewed, second.errors, second.skipped) shouldBe listOf(0, 0, 1)
			second.jobs.single().newlyLostSignatures shouldBe 0
			second.jobs.single().files.single().warnings.shouldBeEmpty()
			file.readBytes() shouldBe renewed
		}
	}

	test("a verdict cached while a signature is lost names it, and ends with the archive timestamp of the others") {
		val archived = archivedInTime(signers[0])
		val alone = fileWith(archived)
		val withLost = fileWith(
			signedThen(late("B Lost"), PADES_BASELINE_T, beforeCrls, document = archived, under = withShortServer),
		)
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())

		assess(alone, cache = cache) shouldBe RenewalAssessment.notNeeded()
		val judged = assess(withLost, cache = cache)
		val entry = cache.get(withLost.absolutePath).shouldNotBeNull()

		entry.earliestRenewalAt shouldBe cache.get(alone.absolutePath).shouldNotBeNull().earliestRenewalAt
		entry.terminal.shouldBeFalse()
		judged.lost().map { it.first } shouldBe listOf("B Lost")
		assess(withLost, cache = cache) shouldBe judged
	}

	test("a document is past its deadline only when all its signatures are lost, and only that verdict is kept") {
		val first = late("A Lost")
		val second = expired("B Lost", later = (-5).minutes)
		val one = signedThen(first, PADES_BASELINE_T, beforeCrls)
		val both = fileWith(signedThen(second, PADES_BASELINE_T, beforeCrls, document = one))
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())

		assess(both, cache = cache) shouldBe RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(first))
		cache.get(both.absolutePath).shouldNotBeNull().terminal.shouldBeTrue()
	}

	test("a signature whose certificate has expired is not lost while revocation data from before can still be had") {
		val end = Date((scene.crlsIssued + 30.minutes).toEpochMilliseconds())
		val signer = scene.signer("B Expired", "/early.crl", otherSigners, validTo = end)
		listOf(
			timestampedInTime(signer),
			signedThen(signer, PADES_BASELINE_T, beforeCrls, document = archivedInTime(signers[0])),
		).forAll { document ->
			val file = fileWith(document)
			val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
			val run = renewalOf(file)

			scene.withdraw("/early.crl")
			val unanswered = assess(file, cache = cache)
			val keptWithoutAnswer = cache.get(file.absolutePath)
			scene.publish("/early.crl", otherSigners)
			val answered = assess(file, cache = cache)

			(unanswered.need == RenewalNeed.UNRECOVERABLE || unanswered.lostSignatures.size == 1).shouldBeTrue()
			keptWithoutAnswer.shouldBeNull()
			answered.copy(signaturesBelowLt = emptySet()) shouldBe RenewalAssessment.needed(RenewalReason.BELOW_LT)
			answered.signaturesBelowLt.size shouldBe 1
			run().shouldNotBeNull().renewed shouldBe 1
			val renewed = validated(file.readBytes())
			levelsOf(renewed).toSet() shouldBe setOf(PADES_BASELINE_LTA)
			renewed.signatures.first().indication shouldBe ValidationIndication.TOTAL_PASSED
			run().shouldNotBeNull().skipped shouldBe 1
		}
	}

	test("a signature is given up for good only once every address in its certificate has answered") {
		val expiry = scene.crlsIssued - 10.minutes
		val signer = scene.signer(
			"B Expired", "/after.crl", otherSigners,
			validTo = Date(expiry.toEpochMilliseconds()), ocsp = "/after.ocsp",
		)
		scene.publish("/after.crl", otherSigners)
		val file = fileWith(timestampedInTime(signer))
		val lost = RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(signer))
		val caches = List(2) { FileRenewalCheckCache(File(tempdir(), "cache.json").toPath()) }

		assess(file, cache = caches[0]) shouldBe lost
		caches[0].get(file.absolutePath).shouldBeNull()

		scene.answerOcsp("/after.ocsp", signer, otherSigners, responder = otherSigners)
		assess(file, cache = caches[1]) shouldBe lost
		caches[1].get(file.absolutePath).shouldNotBeNull().terminal.shouldBeTrue()

		scene.answerOcsp("/after.ocsp", signer, otherSigners, responder = otherSigners, since = expiry - 60.minutes)
		assess(file, cache = caches[0]).reason shouldBe RenewalReason.BELOW_LT
		renewalOf(file)().shouldNotBeNull().renewed shouldBe 1
		validated(file.readBytes()).signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
	}

	test("a signature is given up for good also when its authority issued the certificate of a timestamp server") {
		val server = scene.tsaOf(otherSigners, "/server.crl").url
		val sameAuthority = ResolvedConfig.resolve(
			scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
				.copy(timestampServer = TimestampServerConfig(url = server)),
			null, null,
		).shouldBeRight()
		val end = Date((scene.crlsIssued - 10.minutes).toEpochMilliseconds())
		scene.publish("/signer.crl", otherSigners)

		mapOf("/server.crl" to true, "/signer.crl" to true, "/nowhere.crl" to false).forEach { (path, hasAnswered) ->
			withClue(path) {
				val signer = scene.signer("B Expired", path, otherSigners, validTo = end)
				val file = fileWith(timestampedInTime(signer, sameAuthority))
				val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())

				assess(file, cache = cache) shouldBe
					RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(signer))
				(cache.get(file.absolutePath)?.terminal == true) shouldBe hasAnswered
			}
		}
	}

	test("a signature whose certificate has expired is looked at also while another has no timestamp yet") {
		scene.publish("/beside.crl", otherSigners)

		/** A document by a signer whose certificate ended [later] than the lists were issued. */
		suspend fun by(later: Duration): ByteArray {
			val end = Date((scene.crlsIssued + later).toEpochMilliseconds())
			return timestampedInTime(scene.signer("A Expired", "/beside.crl", otherSigners, validTo = end))
		}

		listOf(by(30.minutes) to 0, timestampedInTime(pinned) to 0, by((-10).minutes) to 1).forEach { (signed, lost) ->
			val file = fileWith(sign(signed, signers[1], PADES_BASELINE_B).outputBytes)
			val run = renewalOf(file)
			val judged = assess(file)
			val job = run().shouldNotBeNull().jobs.single()

			judged.reason shouldBe RenewalReason.BELOW_LT
			judged.lostSignatures.size shouldBe lost
			job.files.single().status shouldBe RenewFileStatus.Status.RENEWED
			job.newlyLostSignatures shouldBe lost
			run().shouldNotBeNull().jobs.single().newlyLostSignatures shouldBe 0
			if (lost == 0) validLevelsOf(file.readBytes()) shouldBe List(2) { PADES_BASELINE_LTA }
		}
	}

	test("a document of lost signatures asks for no timestamp, also when one never had any and may get one") {
		val allowing = ValidationConfig(allowExpiredCertificate = true)
		val end = Date((scene.crlsIssued - 10.minutes).toEpochMilliseconds())
		scene.publish("/both.crl", otherSigners)
		val (first, second) = listOf("A Late", "B Late").map { scene.signer(it, "/both.crl", otherSigners, validTo = end) }
		val file = fileWith(signedThen(second, PADES_BASELINE_B, document = timestampedInTime(first)))
		val caches = List(2) { FileRenewalCheckCache(File(tempdir(), "cache.json").toPath()) }
		val asked = scene.tsa.requestedDigests.size

		listOf(true, false).zip(caches).forEach { (isPublished, cache) ->
			if (!isPublished) scene.withdraw("/both.crl")

			assess(file, lenient, cache) shouldBe RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(first))
			(cache.get(file.absolutePath)?.terminal == true) shouldBe isPublished
			renewalOf(file, validation = allowing)().shouldNotBeNull().jobs.single().files.single().status shouldBe
				RenewFileStatus.Status.UNRECOVERABLE
		}
		scene.tsa.requestedDigests.size shouldBe asked
	}

	test("a signature whose expired certificate needs no revocation data is not lost") {
		val file = fileWith(timestampedInTime(pinned))

		assess(file.readBytes()) shouldBe RenewalAssessment.needed(RenewalReason.BELOW_LT)
		renewalOf(file)().shouldNotBeNull().renewed shouldBe 1
		validLevelsOf(file.readBytes()) shouldBe listOf(PADES_BASELINE_LTA)
		renewalOf(file)().shouldNotBeNull().skipped shouldBe 1
	}

	test("an archive timestamp that is due is renewed at once when old data of another signature cannot be replaced") {
		scene.publish("/old.crl", otherSigners)
		val document = sign(
			archivedInTime(signers[0], withShortServer), scene.signer("B Outdated", "/old.crl", otherSigners),
			PADES_BASELINE_LT,
		).outputBytes

		scene.withdraw("/old.crl")
		val withoutNewer = fileWith(document)
		assess(document).reason shouldBe RenewalReason.TIMESTAMP_EXPIRING
		renewalOf(withoutNewer)().shouldNotBeNull().renewed shouldBe 1
		validLevelsOf(withoutNewer.readBytes()) shouldBe List(2) { PADES_BASELINE_LTA }

		scene.publish("/old.crl", otherSigners, age = Duration.ZERO)
		val withNewer = fileWith(document)
		assess(document).reason shouldBe RenewalReason.LT_REFRESH_NEEDED
		renewalOf(withNewer)().shouldNotBeNull().renewed shouldBe 1
		validLevelsOf(withNewer.readBytes()) shouldBe List(2) { PADES_BASELINE_LTA }
		assess(withNewer.readBytes()).need shouldBe RenewalNeed.NOT_NEEDED
	}

	test("an archive timestamp that is due is renewed at once when a refresh would lack data for its own server") {
		val server = scene.tsaOf(otherAuthority, "/gone.crl", 30)
		val archiving = ResolvedConfig.resolve(
			scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
				.copy(timestampServer = TimestampServerConfig(url = server.url)),
			null, null,
		).shouldBeRight()
		scene.publish("/newer.crl", otherSigners)
		val document = sign(
			archivedInTime(signers[0], archiving), scene.signer("B Outdated", "/newer.crl", otherSigners),
			PADES_BASELINE_LT,
		).outputBytes
		scene.publish("/newer.crl", otherSigners, age = Duration.ZERO)
		assess(document).reason shouldBe RenewalReason.LT_REFRESH_NEEDED

		scene.withdraw("/gone.crl")
		val file = fileWith(document)
		assess(document).reason shouldBe RenewalReason.TIMESTAMP_EXPIRING
		renewalOf(file)().shouldNotBeNull().renewed shouldBe 1
		validLevelsOf(file.readBytes()) shouldBe List(2) { PADES_BASELINE_LTA }
	}

	test("old revocation data is refreshed although data for a lost signature beside it will always be missing") {
		scene.publish("/again.crl", otherSigners)
		val outdated = sign(
			archivedInTime(signers[0], withShortServer), scene.signer("B Outdated", "/again.crl", otherSigners),
			PADES_BASELINE_LT,
		).outputBytes
		val lost = late("C Lost")
		scene.publish("/again.crl", otherSigners, age = Duration.ZERO)
		val judged = assess(signedThen(lost, PADES_BASELINE_T, beforeCrls, document = outdated))

		judged.reason shouldBe RenewalReason.LT_REFRESH_NEEDED
		judged.lost() shouldBe listOf("C Lost" to endOf(lost))
	}

	test("a signature at B-B whose certificate has expired ends the renewal of its document, unless that is allowed") {
		val expired = expired("B Expired")
		val file = fileWith(signedThen(expired, PADES_BASELINE_B, document = signedAt(listOf(PADES_BASELINE_LTA))))
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())

		assess(file, cache = cache) shouldBe RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, endOf(expired))
		cache.get(file.absolutePath).shouldBeNull()
		extend(file.readBytes(), PADES_BASELINE_LTA).shouldBeLeft()
		assess(file, lenient, cache).reason shouldBe RenewalReason.BELOW_LT
		levelsOf(validated(extend(file.readBytes(), PADES_BASELINE_LTA, lenient).shouldBeRight().outputBytes)) shouldBe
			List(2) { PADES_BASELINE_LTA }
	}

	test("a signature at B-T whose certificate has expired is archived while revocation data that counts is there") {
		val expired = expired("B Expired")
		val file = fileWith(
			signedThen(expired, PADES_BASELINE_T, beforeCrls, document = signedAt(listOf(PADES_BASELINE_LTA))),
		)
		val run = renewalOf(file)

		assess(file.readBytes()) shouldBe RenewalAssessment.needed(RenewalReason.BELOW_LT)
		run().shouldNotBeNull().renewed shouldBe 1
		levelsOf(validated(file.readBytes())) shouldBe List(2) { PADES_BASELINE_LTA }
		run().shouldNotBeNull().skipped shouldBe 1
	}

	test("a signature at B-LT is lost too when its data was issued after its certificate had expired") {
		val sound = signedThen(signers[0], PADES_BASELINE_LT, beforeCrls)
		val file = fileWith(signedThen(late("B Lost"), PADES_BASELINE_LT, beforeCrls, document = sound))
		val run = renewalOf(file)

		levelsOf(validated(file.readBytes())) shouldBe List(2) { PADES_BASELINE_LT }
		val judged = assess(file)
		judged.reason shouldBe RenewalReason.LT_NOT_SEALED
		judged.lost().map { it.first } shouldBe listOf("B Lost")
		run().shouldNotBeNull().renewed shouldBe 1
		validated(file.readBytes()).signatures.associate { it.signedBy to it.indication }["A First"] shouldBe
			ValidationIndication.TOTAL_PASSED
		run().shouldNotBeNull().skipped shouldBe 1
	}

	test("a document with no signature but a lost one at B-LT has an extension look for data that counts") {
		val expiry = scene.crlsIssued - 10.minutes
		val lost = scene.signer("A Lost", "/other.crl", otherAuthority, validTo = Date(expiry.toEpochMilliseconds()))
		val alone = signedThen(lost, PADES_BASELINE_LT, beforeCrls, under = withOtherServer)

		levelsOf(validated(alone)) shouldBe listOf(PADES_BASELINE_LT)
		assess(alone) shouldBe
			RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, endOf(lost), deadlineIsFinal = true)
	}

	test("an archive timestamp that is due is renewed also by a job that brings up no lower signature") {
		listOf(withShortServer to RenewFileStatus.Status.RENEWED, lenient to RenewFileStatus.Status.SKIPPED_BY_POLICY)
			.forAll { (archiving, status) ->
				val document = sign(archivedInTime(signers[0], archiving), signers[1], PADES_BASELINE_B).outputBytes
				val file = fileWith(document)

				val row = renewalOf(file, promotes = false)().shouldNotBeNull().jobs.single().files.single()
				row.status shouldBe status

				(file.readBytes().contentEquals(document)) shouldBe (status != RenewFileStatus.Status.RENEWED)
			}
	}

	test("an archive timestamp that is due is renewed although no revocation data can be had for a later signature") {
		val unpublished = scene.signer("B Unpublished", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority)
		val archived = archivedInTime(signers[0], withShortServer)
		val file = fileWith(sign(archived, unpublished, PADES_BASELINE_T).outputBytes)
		val run = renewalOf(file)

		val first = run().shouldNotBeNull()
		val renewed = file.readBytes()
		val second = run().shouldNotBeNull()

		first.jobs.single().files.single().status shouldBe RenewFileStatus.Status.RENEWED
		levelsOf(validated(renewed)) shouldBe listOf(PADES_BASELINE_LTA, PADES_BASELINE_T)
		assess(renewed) shouldBe
			RenewalAssessment.needed(RenewalReason.BELOW_LT, endOf(unpublished), deadlineIsFinal = true)
		second.jobs.single().files.single().status shouldBe RenewFileStatus.Status.ERROR
		file.readBytes() shouldBe renewed
	}

	/**
	 * What renewal finds of a document whose first signature was made in the way that begins the row, and whose second
	 * one in that of the column, by the state of the second signer's certificate. A `+` says that the second signature
	 * is lost. One at B-LT or higher brings the first one to its own level, or to that of a baseline signature.
	 */
	val verdicts = mapOf(
		"is valid" to """
			             B-B           B-T             B-LT            B-LTA       PKCS7-LTA
			B-B          BELOW_LT      BELOW_LT        LT_NOT_SEALED   NOT_NEEDED  NOT_NEEDED
			B-T          BELOW_LT      BELOW_LT        LT_NOT_SEALED   NOT_NEEDED  NOT_NEEDED
			B-LT         BELOW_LT      BELOW_LT        LT_NOT_SEALED   NOT_NEEDED  NOT_NEEDED
			B-LTA        BELOW_LT      BELOW_LT        LT_NOT_SEALED   NOT_NEEDED  NOT_NEEDED
			PKCS7-LTA    BELOW_LT      BELOW_LT        LT_NOT_SEALED   NOT_NEEDED  NOT_NEEDED
		""",
		"has expired" to """
			             B-B           B-T             B-LT            B-LTA       PKCS7-LTA
			B-B          UNRECOVERABLE BELOW_LT+       LT_NOT_SEALED+  NOT_NEEDED  NOT_NEEDED
			B-T          UNRECOVERABLE BELOW_LT+       LT_NOT_SEALED+  NOT_NEEDED  NOT_NEEDED
			B-LT         UNRECOVERABLE LT_NOT_SEALED+  LT_NOT_SEALED+  NOT_NEEDED  NOT_NEEDED
			B-LTA        UNRECOVERABLE NOT_NEEDED+     NOT_NEEDED+     NOT_NEEDED  NOT_NEEDED
			PKCS7-LTA    UNRECOVERABLE NOT_NEEDED+     NOT_NEEDED+     NOT_NEEDED  NOT_NEEDED
		""",
	)

	/** The documents of the table with their first signature alone, each made once. */
	val signedOnce = mutableMapOf<String, ByteArray>()

	verdicts.forEach { (state, table) ->
		val signer = if (state == "is valid") signers[1] else late("B Late")
		val rows = table.trim().lines().map { it.trim().split(Regex(" +")) }
		rows.drop(1).forEach { row ->
			val first = row.first()
			rows.first().zip(row.drop(1)).forEach { (second, verdict) ->
				test("[$first, $second], where the certificate of the second signer $state, is $verdict") {
					val once =
						signedOnce.getOrPut(first) { signedAs(first, signers[0], scene.plainPdf(), untimed = true) }
					val file = fileWith(signedAs(second, signer, once, untimed = first == "B-B"))
					val run = renewalOf(file)

					val judged = assess(file)
					val found = if (judged.need == RenewalNeed.NEEDED) judged.reason.toString() else judged.need.name
					found + "+".repeat(judged.lostSignatures.size) shouldBe verdict
					List(2) { run().shouldNotBeNull().jobs.single().files.single().status } shouldBe when {
						judged.need == RenewalNeed.NEEDED ->
							listOf(RenewFileStatus.Status.RENEWED, RenewFileStatus.Status.SKIPPED)
						judged.need == RenewalNeed.UNRECOVERABLE -> List(2) { RenewFileStatus.Status.UNRECOVERABLE }
						else -> List(2) { RenewFileStatus.Status.SKIPPED }
					}
				}
			}
		}
	}

	test("an archived signature without a baseline level needs nothing, nor does it write off a later one") {
		val archived = signedAs("PKCS7-LTA", expired("A Expired"), scene.plainPdf(), untimed = true)

		assess(archived) shouldBe RenewalAssessment.notNeeded()
		assess(sign(archived, signers[1], PADES_BASELINE_B).outputBytes) shouldBe
			RenewalAssessment.needed(RenewalReason.BELOW_LT, endOf(signers[1]), deadlineIsFinal = true)
	}

	test("a PKCS#7 signature whose certificate needs no revocation data does not make that of another doubted") {
		val pinned = scene.signer("A Pinned", LoopbackSigning.MISSING_CRL, scene.unpublishedAuthority)
		val trust = authorities()
		trust.add(TrustScope.Global, pinned.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
		val repository = scene.archiving(trust)
		val archived = repository.extendDocument(
			ArchivingParameters(
				pdfSignedAsPkcs7(pinned, scene.unpublishedAuthority.certificate, scene.plainPdf()),
				"contract.pdf", PADES_BASELINE_LTA, config,
			),
		).shouldBeRight().outputBytes
		val both = scene.signing(signers[1], trust)
			.signDocument(scene.parameters(signers[1], PADES_BASELINE_LTA, archived, config))
			.shouldBeRight().outputBytes

		val inspected = repository.getDocumentTimestampInfo(both, config).shouldBeRight()
		inspected.level shouldBe PADES_BASELINE_LTA
		inspected.ltMaterialUsable.shouldBeTrue()
	}

	/** The attribute with which a CAdES signature names its certificate, that of the first signer. */
	val signedCertificate = Attribute(
		PKCSObjectIdentifiers.id_aa_signingCertificateV2,
		DERSet(
			SigningCertificateV2(
				ESSCertIDv2(MessageDigest.getInstance("SHA-256").digest(signers[0].certificate.encoded)),
			),
		),
	)

	/** The attribute with which a CAdES signature names the policy it was made under. */
	val signaturePolicy = Attribute(
		PKCSObjectIdentifiers.id_aa_ets_sigPolicyId,
		DERSet(
			SignaturePolicyId(
				ASN1ObjectIdentifier("1.2.3.4.5"),
				OtherHashAlgAndValue(
					AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256),
					DEROctetString(ByteArray(32)),
				),
			),
		),
	)

	mapOf(
		"PAdES-BES" to listOf(signedCertificate),
		"PAdES-EPES" to listOf(signedCertificate, signaturePolicy),
		"PDF-NOT-ETSI" to emptyList(),
	).forEach { (level, attributes) ->
		test("a signature DSS reads at $level is archived by one run and left alone by the next") {
			val file = fileWith(
				pdfSignedAsPkcs7(
					signers[0], scene.signerCa, scene.plainPdf(),
					subFilter = COSName.getPDFName("ETSI.CAdES.detached"), attributes = attributes, dated = false,
				),
			)
			val run = renewalOf(file)

			validated(file.readBytes()).signatures.single().signatureLevel shouldBe level
			assess(file).reason shouldBe RenewalReason.BELOW_LT
			run().shouldNotBeNull().renewed shouldBe 1
			val archived = file.readBytes()
			assess(file) shouldBe RenewalAssessment.notNeeded()
			run().shouldNotBeNull().skipped shouldBe 1
			file.readBytes() shouldBe archived
		}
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
		val judged = assess(archivedAfter(lost, signers[1]))
		judged.need shouldBe RenewalNeed.NOT_NEEDED
		judged.lost() shouldBe listOf("A Lost" to endOf(lost))
	}

	test("revocation data of an archived signature that is doubted or old asks for no refresh of a later one") {
		val doubted = archivedWithDoubt(expired("Expired Before The CRLs", later = -10.minutes))
		val old = signedThen(signers[0], PADES_BASELINE_LTA)

		listOf(doubted, old).forAll { archived ->
			val document = signedThen(signers[1], PADES_BASELINE_LT, beforeCrls, document = archived)

			assess(document).reason shouldBe RenewalReason.LT_NOT_SEALED
		}
	}

	test("beside an archived signature, old revocation data of one at B-LT is refreshed, and doubted data is not") {
		val archived = archivedWithDoubt(expired("Expired First", later = -20.minutes))
		val doubted = expired("Expired Second", later = -10.minutes)

		assess(signedThen(signers[1], PADES_BASELINE_LT, document = archived)).reason shouldBe
			RenewalReason.LT_REFRESH_NEEDED
		val beside = assess(signedThen(doubted, PADES_BASELINE_LT, beforeCrls, document = archived))
		beside.need shouldBe RenewalNeed.NOT_NEEDED
		beside.lost() shouldBe listOf("Expired Second" to endOf(doubted))
	}

	test("a verdict cached by a version that recorded no algorithm dates is not replayed for such a document") {
		val lost = fileWith(signedThen(late("A Lost"), PADES_BASELINE_T, beforeCrls))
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
