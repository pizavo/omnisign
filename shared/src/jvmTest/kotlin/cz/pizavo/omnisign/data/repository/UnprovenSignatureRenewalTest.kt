package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.LostSignature
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainAll
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.util.Date
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Verifies that renewal saves the other signatures of a document in which the certificate of one has expired and no
 * timestamp that counts proves that this one was made before, as when the timestamp server that made its timestamp
 * publishes no revocation list any more.
 *
 * DSS extends every signature of a document or none, and refuses for the sake of such a signature. An archive
 * timestamp that is due would then never be renewed, and the protection of the signatures it covers would end. So a
 * renewal reports the signature as lost, and goes on without it. An extension that a user asks for is refused as
 * before, and so is every renewal when there is no other signature to save.
 */
class UnprovenSignatureRenewalTest : FunSpec({

	timeout = 3.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))

	/** Issues the certificate of the timestamp server whose seals are due as soon as they are made. */
	val sealing = scene.authority("OmniSign Sealing Timestamp CA")

	/** Issues the certificate of the timestamp server whose revocation list a test can take down ([silence]). */
	val silent = scene.authority("OmniSign Silent Timestamp CA")

	/** Issues certificates whose revocation list a test publishes itself. */
	val otherSigners = scene.authority("OmniSign Other Signer CA")

	/** A time before the revocation lists were issued, so that they say something of a signature timestamped then. */
	val beforeCrls = scene.crlsIssued - 30.minutes

	/** A configuration that signs also with an expired certificate, with timestamps from the server at [url]. */
	fun lenient(url: String = scene.tsa.url): ResolvedConfig = ResolvedConfig.resolve(
		scene.global(validation = ValidationConfig(allowExpiredCertificate = true))
			.copy(timestampServer = TimestampServerConfig(url = url)),
		null, null,
	).shouldBeRight()

	val strict = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()
	val lasting = lenient()
	val shortLived = lenient(scene.tsaOf(sealing, "/short.crl", 30).url)
	val silenced = lenient(scene.tsaOf(silent, "/silent.crl").url)

	val first = scene.signer("A First")
	val third = scene.signer("C Third")

	/** A signer whose certificate has expired, though after the revocation lists were issued, so that they count. */
	val expired = scene.signer("B Expired", validTo = Date((scene.crlsIssued + 30.minutes).toEpochMilliseconds()))

	/** A signer whose certificate had expired when the revocation lists were issued, so that none counts for it. */
	val late = scene.signer("B Late", validTo = Date((scene.crlsIssued - 10.minutes).toEpochMilliseconds()))

	/** A store that trusts the authorities of the signers, and those of the timestamp servers for timestamps. */
	suspend fun authorities(): TrustStore = scene.trusting(scene.signerCa, otherSigners.certificate).also { store ->
		listOf(scene.timestampCa, sealing.certificate, silent.certificate).forEach {
			store.add(TrustScope.Global, it.encoded, TrustedCertificateType.TSA).shouldBeRight()
		}
	}

	/**
	 * This document once [signer] has signed it at [level] with the timestamp server of [under], whose timestamps state
	 * [times] in the order they are asked for, all of which have to be.
	 */
	suspend fun ByteArray.signedBy(
		signer: TestPki.Leaf,
		level: SignatureLevel,
		under: ResolvedConfig,
		vararg times: Instant,
	): ByteArray {
		scene.timestampTimes += times
		return scene.signing(signer, authorities())
			.signDocument(scene.parameters(signer, level, this, under)).shouldBeRight()
			.outputBytes.also { scene.timestampTimes.shouldBeEmpty() }
	}

	/** A document [first] archived with the timestamp server of [under]. */
	suspend fun archivedUnder(under: ResolvedConfig): ByteArray =
		scene.plainPdf().signedBy(first, PADES_BASELINE_LTA, under)

	/** This document signed by [signer] with a timestamp in time, from the server that a test can [silence]. */
	suspend fun ByteArray.signedInTimeBy(signer: TestPki.Leaf): ByteArray =
		signedBy(signer, PADES_BASELINE_T, silenced, beforeCrls)

	/** Take the revocation list of the silent timestamp server down, or put it up again. */
	fun silence(isSilent: Boolean = true) =
		if (isSilent) scene.withdraw("/silent.crl") else scene.publish("/silent.crl", silent)

	beforeTest { silence(false) }

	/** A file that holds [document]. */
	fun fileWith(document: ByteArray): File = File(tempdir(), "contract.pdf").apply { writeBytes(document) }

	/** What the renewal check, with [cache] if it has one, finds that the document in [file] needs under [under]. */
	suspend fun assess(
		file: File,
		under: ResolvedConfig = strict,
		cache: RenewalCheckCache? = null,
	): RenewalAssessment {
		val trust = authorities()
		val repository = if (cache == null) scene.archiving(trust) else scene.archiving(trust, cache)
		return repository.needsArchivalRenewal(file.absolutePath, resolvedConfig = under).shouldBeRight()
	}

	/** The renewal of the document in [file] by a job that brings up signatures below B-LT if it [promotes] them. */
	suspend fun renewalOf(file: File, promotes: Boolean = true): RenewBatchUseCase {
		val trust = authorities()
		return scene.renewing(file, promotes) { scene.archiving(trust, configuration = it) }
	}

	/** What one run did to its only document. */
	suspend fun RenewBatchUseCase.once(): RenewJobResult = this().shouldNotBeNull().jobs.single()

	/** What validation says of each signature of [document], by the name of its signer: how it ended and its level. */
	suspend fun verdicts(document: ByteArray): Map<String, Pair<ValidationIndication, String>> =
		DssValidationRepository(scene.factory, authorities(), DssWarningSanitizer(), DocumentInputErrorDetector())
			.validateDocument(ValidationParameters(document, "contract.pdf", resolvedConfig = strict))
			.shouldBeRight().signatures.associate { it.signedBy to (it.indication to it.signatureLevel) }

	/** The verdicts on [signers] when each of their signatures is archived and valid. */
	fun archived(vararg signers: String) =
		signers.associateWith { ValidationIndication.TOTAL_PASSED to "PAdES-BASELINE-LTA" }

	/**
	 * Check that one run renews the document in [file], that it names [lost] once and the cause it [says], that the
	 * signatures of [saved] are archived and valid then, and that the next run finds nothing left to do.
	 */
	suspend fun checkSaved(file: File, lost: String, says: String, vararg saved: String, promotes: Boolean = true) {
		val run = renewalOf(file, promotes)

		val renewed = run.once()
		val bytes = file.readBytes()
		val again = run.once()

		val row = renewed.files.single()
		withClue(row) { row.status shouldBe Status.RENEWED }
		renewed.newlyLostSignatures shouldBe 1
		row.warnings.filter { "contract.pdf: the signature of $lost can" in it }.single() shouldContain says
		verdicts(bytes) shouldContainAll archived(*saved)
		withClue(again) { again.files.single().status shouldBe Status.SKIPPED }
		again.newlyLostSignatures shouldBe 0
		again.files.single().warnings.shouldBeEmpty()
		file.readBytes() shouldBe bytes
	}

	val unproven = "no timestamp that counts proves that it was made before"

	mapOf(expired to unproven, late to "before revocation data that counts for it was embedded")
		.forEach { (signer, cause) ->
			val name = signer.certificate.subjectX500Principal.name.substringAfter("CN=").substringBefore(',')

			test("an archive timestamp that is due is renewed beside a signature by $name that nobody can prove") {
				val document = archivedUnder(shortLived).signedInTimeBy(signer)
				silence()
				listOf(true, false).forAll { promotes ->
					val file = fileWith(document)
					assess(file).reason shouldBe RenewalReason.TIMESTAMP_EXPIRING

					checkSaved(file, name, cause, "A First", promotes = promotes)
				}
			}
		}

	test("a signature that is archived already but was timestamped too late is no reason to refuse the others either") {
		val document = archivedUnder(shortLived).signedBy(expired, PADES_BASELINE_LTA, shortLived)
		val file = fileWith(document)

		assess(file, lasting).lostSignatures.shouldBeEmpty()
		assess(file).lostSignatures.single().isUnproven.shouldBeTrue()
		checkSaved(file, "B Expired", unproven, "A First")

		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
		assess(file, cache = cache).lostSignatures.shouldBeEmpty()
		cache.get(file.absolutePath).shouldNotBeNull()
	}

	test("a signature without a timestamp is archived beside an unprovable one") {
		val document = archivedUnder(shortLived).signedInTimeBy(expired).signedBy(third, PADES_BASELINE_B, strict)
		silence()

		checkSaved(fileWith(document), "B Expired", unproven, "A First", "C Third")
	}

	test("a signature without a timestamp is archived also beside one that got its timestamp too late") {
		val document = archivedUnder(lasting).signedBy(expired, PADES_BASELINE_T, lasting)
			.signedBy(third, PADES_BASELINE_B, strict)

		checkSaved(fileWith(document), "B Expired", unproven, "A First", "C Third")
	}

	test("old revocation data is refreshed and sealed in one run beside an unprovable signature") {
		scene.publish("/again.crl", otherSigners)
		val outdated = scene.signer("C Outdated", "/again.crl", otherSigners)
		val documents = listOf(lasting, shortLived).map {
			archivedUnder(it).signedBy(outdated, PADES_BASELINE_LT, lasting).signedInTimeBy(expired)
		}
		scene.publish("/again.crl", otherSigners, age = 0.minutes)
		silence()
		documents.map { fileWith(it) }.forAll { file ->
			assess(file).reason shouldBe RenewalReason.LT_REFRESH_NEEDED

			checkSaved(file, "B Expired", unproven, "A First", "C Outdated")
		}
	}

	test("a signature is unprovable only until the revocation list of its timestamp server can be had again") {
		val file = fileWith(archivedUnder(lasting).signedInTimeBy(expired))
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
		val run = renewalOf(file)
		silence()
		val asked = scene.tsa.requestedDigests.size

		val judged = assess(file, cache = cache)
		judged.need shouldBe RenewalNeed.NOT_NEEDED
		judged.lostSignatures.map { it.copy(id = "") } shouldBe listOf(
			LostSignature("", "B Expired", expired.certificate.notAfter.toKotlinInstant(), isUnproven = true),
		)
		cache.get(file.absolutePath).shouldBeNull()
		run.once().let { listOf(it.files.single().status, it.newlyLostSignatures) } shouldBe listOf(Status.SKIPPED, 1)
		scene.tsa.requestedDigests.size shouldBe asked

		silence(false)
		run.once().let { listOf(it.files.single().status, it.newlyLostSignatures) } shouldBe listOf(Status.RENEWED, 0)
		verdicts(file.readBytes()).mapValues { (_, verdict) -> verdict.second } shouldBe
			listOf("A First", "B Expired").associateWith { "PAdES-BASELINE-LTA" }
	}

	test("a signature that cannot be proven is not given up while its document has no other to save") {
		val alone = scene.plainPdf().signedBy(expired, PADES_BASELINE_LTA, shortLived)
		val another = scene.signer("B Expired too", validTo = expired.certificate.notAfter)
		listOf(alone, alone.signedBy(another, PADES_BASELINE_LTA, shortLived)).forAll { document ->
			val file = fileWith(document)
			val run = renewalOf(file)

			val judged = assess(file)
			judged.reason to judged.lostSignatures shouldBe (RenewalReason.TIMESTAMP_EXPIRING to emptyList())
			List(2) { run.once().files.single().status } shouldBe List(2) { Status.ERROR }
			file.readBytes() shouldBe document
		}
	}

	test("an extension goes on without the signatures that were given up, and no others") {
		val document = archivedUnder(shortLived).signedInTimeBy(expired)
		silence()
		val lost = assess(fileWith(document)).lostSignatures.mapTo(mutableSetOf()) { it.id }

		/** What the extension of the document gives when the signatures [givenUp] were given up. */
		suspend fun extendedWithout(givenUp: Set<String>) = scene.archiving(authorities()).extendDocument(
			ArchivingParameters(document, "contract.pdf", PADES_BASELINE_LTA, strict, lostSignatures = givenUp),
		)

		listOf(emptySet(), setOf("another")).forAll { givenUp ->
			extendedWithout(givenUp).shouldBeLeft().details.shouldNotBeNull() shouldContain "no POE"
		}
		val extended = extendedWithout(lost).shouldBeRight()
		extended.achievedLevel shouldBe PADES_BASELINE_LTA
		extended.revocationDataMissing shouldBe false
	}
})
