package cz.pizavo.omnisign.data.repository

import arrow.core.getOrElse
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.LostSignature
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a signature counts for what it is although the document holds a copy of it that does not verify, to
 * which DSS gives the same identifier ([withCopiedSignature]): signing, extending and renewing do with the document
 * what they do without the copy, and name the copy as a broken signature once. The same goes for a copy that nobody can
 * verify, as it has lost its certificates ([withoutCertificates]).
 */
class CopiedSignatureTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))
	val first = scene.signer("A First")
	val second = scene.signer("B Second")

	/** A signer whose certificate has expired, but not before the CRLs were issued. */
	val expired = scene.signer("A Expired", validTo = Date((scene.crlsIssued + 30.minutes).toEpochMilliseconds()))
	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** [config] with which an expired certificate signs too. */
	val lenient = ResolvedConfig
		.resolve(scene.global(validation = ValidationConfig(allowExpiredCertificate = true)), null, null)
		.shouldBeRight()

	/** A store that trusts the authority of the signers, and that of the timestamp server for timestamps. */
	suspend fun authorities(): TrustStore = scene.trusting(scene.signerCa).also {
		it.add(TrustScope.Global, scene.timestampCa.encoded, TrustedCertificateType.TSA).shouldBeRight()
	}

	/** What [signer] signing [document] at [level] gives under the configuration [under]. */
	suspend fun trySigning(
		document: ByteArray,
		signer: TestPki.Leaf,
		level: SignatureLevel,
		under: ResolvedConfig = config,
	): OperationResult<SigningResult> =
		scene.signing(signer, authorities()).signDocument(scene.parameters(signer, level, document, under))

	/** A document that [signer] signed at [level]. */
	suspend fun signedBy(signer: TestPki.Leaf, level: SignatureLevel): ByteArray =
		trySigning(scene.plainPdf(), signer, level, lenient).shouldBeRight().outputBytes

	/** What the extension of [document] to [level] gives. */
	suspend fun extend(document: ByteArray, level: SignatureLevel): OperationResult<ArchivingResult> =
		scene.archiving(authorities()).extendDocument(ArchivingParameters(document, "contract.pdf", level, config))

	/** What validation says of the signatures of [document]. */
	suspend fun verdicts(document: ByteArray): List<SignatureValidationResult> =
		DssValidationRepository(scene.factory, authorities(), DssWarningSanitizer(), DocumentInputErrorDetector())
			.validateDocument(ValidationParameters(document, "contract.pdf", resolvedConfig = config))
			.shouldBeRight().signatures

	/** The signatures that [document] holds. */
	fun held(document: ByteArray): List<HeldSignature> =
		readHeldSignatures(document, CommonCertificateVerifier(), scene.factory.buildPdfObjectFactory())

	/** A file that holds [document]. */
	fun fileWith(document: ByteArray): File = File(tempdir(), "contract.pdf").apply { writeBytes(document) }

	/** What the renewal check finds that [document] needs, without the identifiers DSS gives its signatures. */
	suspend fun assess(document: ByteArray): RenewalAssessment = scene.archiving(authorities())
		.needsArchivalRenewal(fileWith(document).absolutePath, resolvedConfig = config).shouldBeRight()
		.let { found ->
			found.copy(
				signaturesBelowLt = List(found.signaturesBelowLt.size) { "$it" }.toSet(),
				lostSignatures = found.lostSignatures.map { it.copy(id = "") },
			)
		}

	/**
	 * What two renewal runs, one after the other, make of [document]: how many files each renews, could not renew and
	 * gives up, with the number of signatures that it says are lost, and the levels of the sound signatures at the end.
	 */
	suspend fun renewedTwice(document: ByteArray): Pair<List<Pair<List<Int>, Int>>, List<SignatureLevel>> {
		val file = fileWith(document)
		val trust = authorities()
		val run = scene.renewing(file) { scene.archiving(trust, configuration = it) }
		val rows = List(2) {
			val result = run().shouldNotBeNull()
			listOf(result.renewed, result.errors, result.unrecoverable) to result.jobs.single().newlyLostSignatures
		}
		val sound = held(file.readBytes()).filterNot { it.isBroken }
		return rows to sound.map { it.level }
	}

	/** What an operation says itself in these warnings, without the lines of DSS that it hands on as they are. */
	fun List<AnnotatedWarning>.told(): List<LocalizableText.Keyed> =
		map { it.summary }.filterIsInstance<LocalizableText.Keyed>()

	val broken = LocalizableText.of(MessageKey.WARNING_SIGNATURE_BROKEN, "A First")

	/**
	 * The ways to copy a signature: covering a byte less or more after it, in a field that comes before or after the
	 * others, and covering a byte less before it.
	 */
	val copying = listOf<(ByteArray) -> ByteArray>(
		{ it.withCopiedSignature(more = -1) },
		{ it.withCopiedSignature(more = -1, isFirst = true) },
		{ it.withCopiedSignature(more = 1) },
		{ it.withCopiedSignature(more = 1, isFirst = true) },
		{ it.withCopiedSignature(more = -1, before = true) },
	)

	val unverifiable = LocalizableText.of(MessageKey.WARNING_SIGNATURE_UNVERIFIABLE)

	/** The ways to copy a signature without its certificates, among them one that changes nothing else. */
	val stripping = listOf<(ByteArray) -> ByteArray>(
		{ it.withCopiedSignature(more = -1).withoutCertificates() },
		{ it.withCopiedSignature(more = -1, isFirst = true).withoutCertificates() },
		{ it.withCopiedSignature(more = 0).withoutCertificates() },
	)

	/** Documents that [first] signed, by the level at which each is, and one whose signature has no such level. */
	val signed = SignatureLevel.entries.associate<_, String, suspend () -> ByteArray> {
		it.name to { signedBy(first, it) }
	} + ("PKCS#7" to { pdfSignedAsPkcs7(first, scene.signerCa, scene.plainPdf()) })

	test("a signature and a copy of it have identifiers of their own, which later changes leave as they are") {
		copying.forAll { copy ->
			val document = copy(signedBy(first, PADES_BASELINE_B))
			val (before, after) = listOf(document, extend(document, PADES_BASELINE_LTA).shouldBeRight().outputBytes)
				.map(::held)

			before.map { it.isBroken }.sorted() shouldBe listOf(false, true)
			before.map { it.id }.shouldBeUnique()
			after.associate { it.id to it.isBroken } shouldBe before.associate { it.id to it.isBroken }
		}
	}

	signed.forEach { (name, document) ->
		test("a signature at $name is extended as it is without a broken copy of it") {
			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
				val original = document()
				val alone = extend(original, level)

				copying.forAll { copy ->
					val beside = extend(copy(original), level)

					withClue(level) {
						beside.map { it.achievedLevel to it.newSignatureLevel } shouldBe
							alone.map { it.achievedLevel to it.newSignatureLevel }
						beside.map { it.revocationDataMissing to it.missingDataUnobtainable } shouldBe
							alone.map { it.revocationDataMissing to it.missingDataUnobtainable }
						beside.map { it.annotatedWarnings.told().toSet() } shouldBe
							alone.map { it.annotatedWarnings.told().toSet() + broken }
						beside.map { result -> result.annotatedWarnings.told().count { it == broken } }
							.getOrElse { 1 } shouldBe 1
					}
				}
			}
		}

		test("a renewal makes of a signature at $name beside a broken copy what it makes of it alone") {
			val original = document()
			val needed = assess(original)
			val (runs, level) = renewedTwice(original)

			copying.forAll { copy ->
				val beside = copy(original)

				assertSoftly {
					assess(beside) shouldBe needed.copy(lostSignatures = listOf(LostSignature("", "A First", null)))
					renewedTwice(beside) shouldBe (runs.mapIndexed { run, row -> row.copy(second = 1 - run) } to level)
				}
			}
		}

		test("signing goes on at every level after a signature at $name and a broken copy of it") {
			val original = document()
			SignatureLevel.entries.forAll { level ->
				val result = trySigning(copying.first()(original), second, level).shouldBeRight()

				result.signatureLevel shouldBe level.name
				result.annotatedWarnings.told().filter { it.key == MessageKey.WARNING_SIGNATURE_BROKEN } shouldBe
					listOf(broken)
			}
		}
	}

	listOf(PADES_BASELINE_B, PADES_BASELINE_T).forEach { made ->
		test("a copy without its certificate keeps a signature at ${made.name} from nothing, and is told of once") {
			val original = signedBy(first, made)
			val needed = assess(original)
			val (runs, level) = renewedTwice(original)

			stripping.forAll { copy ->
				val document = copy(original)
				held(document).map { it.hasCertificate to it.isBroken }.toSet() shouldBe
					setOf(true to false, false to true)

				listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll {
					val alone = extend(original, it).shouldBeRight()
					val beside = extend(document, it).shouldBeRight()

					beside.achievedLevel shouldBe alone.achievedLevel
					beside.revocationDataMissing shouldBe alone.revocationDataMissing
					beside.annotatedWarnings.told() shouldContainExactlyInAnyOrder
						alone.annotatedWarnings.told() + unverifiable
				}
				SignatureLevel.entries.forAll {
					val result = trySigning(document, second, it).shouldBeRight()

					result.signatureLevel shouldBe it.name
					result.annotatedWarnings.told().filter { told -> told.isAboutBrokenSignature() } shouldBe
						listOf(if (it < PADES_BASELINE_LT) unverifiable else broken)
				}
				assess(document) shouldBe needed.copy(lostSignatures = listOf(LostSignature("", null, null)))
				val (rows, levels) = renewedTwice(document)
				rows shouldBe runs.mapIndexed { run, row -> row.copy(second = 1 - run) }
				levels.toSet() shouldBe level.toSet()
			}
		}
	}

	listOf(PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { made ->
		test("a copy without its certificate is judged by the one that the validation data at ${made.name} has") {
			val original = signedBy(first, made)

			stripping.forAll { copy ->
				val document = copy(original)
				held(document).map { Triple(it.signer, it.hasCertificate, it.isBroken) } shouldContainExactlyInAnyOrder
					listOf(Triple("A First", true, false), Triple("A First", true, true))
				assess(document) shouldBe
					assess(original).copy(lostSignatures = listOf(LostSignature("", "A First", null)))
				extend(document, PADES_BASELINE_LTA).shouldBeRight().annotatedWarnings.told()
					.filter { it.isAboutBrokenSignature() } shouldBe listOf(broken)
			}
		}
	}

	test("a broken copy hides nothing that is wrong with the certificate of the signature") {
		val document = signedBy(expired, PADES_BASELINE_B)
		val day = scene.crlsIssued.plus(30.minutes).toString().substringBefore('T')
		(copying + stripping).forAll { copy ->
			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forAll { level ->
				val alone = extend(document, level).shouldBeLeft()
				val beside = extend(copy(document), level).shouldBeLeft()

				beside.message shouldBe alone.message
				beside.details.faults() shouldBe alone.details.faults()
				alone.details.faults() shouldHaveSize 1
			}
			assess(copy(document)).let { it.need to it.reason } shouldBe
				assess(document).let { it.need to it.reason }
			trySigning(copy(document), second, PADES_BASELINE_LTA).shouldBeLeft()
				.shouldBe(SigningError.earlierCertificateExpired("A Expired", day))
		}
	}

	test("validation shows a signature and a broken copy of it, and says that the file has it twice") {
		val document = signedBy(first, PADES_BASELINE_B)
		copying.forAll { copy ->
			val shown = verdicts(copy(document))

			shown.map { it.signedBy } shouldBe List(2) { "A First" }
			shown.map { it.indication } shouldBe List(2) { ValidationIndication.TOTAL_FAILED }
			val errors = shown.map { result -> result.errors.map { it.english() } }.sortedBy { it.size }
			errors.first() shouldBe listOf("The signed file contains duplicate occurrences of the signature!")
			errors.last() shouldBe errors.first() + "The reference data object is not intact!"
		}
	}

	test("a copy that verifies too is no broken signature") {
		val document = signedBy(first, PADES_BASELINE_B).withCopiedSignature(more = 0)

		val result = extend(document, PADES_BASELINE_LTA).shouldBeRight()

		result.achievedLevel shouldBe PADES_BASELINE_LTA
		result.annotatedWarnings.told().filter { it == broken }.shouldBeEmpty()
	}

	listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
		test("a broken copy of a document timestamp changes nothing for a signature extended to ${level.name}") {
			val document = extend(signedBy(first, PADES_BASELINE_B), level).shouldBeRight().outputBytes
			val copies = listOf(-1 to false, -1 to true, 1 to false, 1 to true).map { (more, isFirst) ->
				document.withCopiedSignature(more, before = true, isFirst = isFirst, type = "/DocTimeStamp")
			}

			copies.forAll { copied ->
				assertSoftly {
					assess(copied) shouldBe assess(document)
					renewedTwice(copied) shouldBe renewedTwice(document)
					extend(copied, PADES_BASELINE_LTA).map { it.achievedLevel to it.revocationDataMissing } shouldBe
						extend(document, PADES_BASELINE_LTA).map { it.achievedLevel to it.revocationDataMissing }
					verdicts(copied).map { listOf(it.signatureLevel, it.indication, it.errors) } shouldBe
						verdicts(document).map { listOf(it.signatureLevel, it.indication, it.errors) }
				}
			}
		}
	}
})

/**
 * What DSS says in this text to be wrong with signatures, without their identifiers. One in 256 of those has fewer
 * digits than the others, as DSS leaves out the zeros in front.
 */
private fun String?.faults(): Set<String> =
	Regex("""S-[0-9A-F]+: ([^;]+)!""").findAll(orEmpty()).map { it.groupValues[1] }.toSet()
