package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.DocumentOutline
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.SigningResult
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.spyk
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that no document leaves signing, extending or renewal that cannot be opened any more: a damaged one that
 * opens only because PDFBox repairs it, and that an incremental update would break, is refused before the key is used
 * and before the timestamp server is asked for anything. So is one with something before the PDF in its file, which
 * DSS adds nothing to. Damage that an update does not make worse stops nothing.
 */
class BreakingDocumentTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))
	val signer = scene.signer("OmniSign Test Signer")
	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** A detector that says of no document that an update breaks it, for one that nobody foresaw. */
	val unaware = spyk<DocumentInputErrorDetector>().also {
		every { it.outline(any()) } returns
			DocumentOutline(losesObjectsInUpdate = false, isSigned = true, mayForbidSignature = false)
	}

	/** A PDF of three pages, with its objects packed into streams as [how] says. */
	fun pdf(how: CompressParameters): ByteArray = PDDocument().use { document ->
		repeat(3) { document.addPage(PDPage()) }
		ByteArrayOutputStream().also { document.save(it, how) }.toByteArray()
	}

	/** This document with [change] made to its text, each byte of which is one character. */
	fun ByteArray.changed(change: (String) -> String): ByteArray =
		change(toString(Charsets.ISO_8859_1)).toByteArray(Charsets.ISO_8859_1)

	/** This document without its end, which says where the cross-reference is. */
	fun ByteArray.cutShort(): ByteArray = changed { it.substringBeforeLast("startxref") }

	/** This document with so much after its end that the end is not found. */
	fun ByteArray.withLongTail(): ByteArray = this + ByteArray(3_000) { 'x'.code.toByte() }

	/** This document with a few bytes after its end. */
	fun ByteArray.withShortTail(): ByteArray = this + "more".encodeToByteArray()

	val packed = pdf(CompressParameters.DEFAULT_COMPRESSION)
	val plain = pdf(CompressParameters.NO_COMPRESSION)

	/** What signing [document] at [level] gives when [detector] is asked about it. */
	suspend fun sign(
		document: ByteArray,
		level: SignatureLevel,
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
	): OperationResult<SigningResult> =
		scene.signing(signer, scene.trusting(scene.signerCa, scene.timestampCa), detector = detector)
			.signDocument(scene.parameters(signer, level, document, config))

	/** What extending [document] to [level] gives when [detector] is asked about it. */
	suspend fun extend(
		document: ByteArray,
		level: SignatureLevel,
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
	): OperationResult<ArchivingResult> =
		scene.archiving(scene.trusting(scene.signerCa, scene.timestampCa), detector = detector)
			.extendDocument(ArchivingParameters(document, "contract.pdf", level, config))

	/** Check that [document] opens and still has all its pages. */
	fun shouldBeWhole(document: ByteArray) {
		Loader.loadPDF(document).use { it.numberOfPages } shouldBe 3
	}

	mapOf(
		"is cut short" to packed.cutShort(),
		"ends long before its file" to packed.withLongTail(),
	).forEach { (how, document) ->
		test("a document with packed objects that $how is signed at no level, and uses no key and no timestamp") {
			shouldBeWhole(document)
			val opened = scene.tokensOpened.get()
			val asked = scene.tsa.requestedDigests.size

			SignatureLevel.entries.forAll { level ->
				sign(document, level).shouldBeLeft() shouldBe SigningError.breaksWhenChanged()
			}

			scene.tokensOpened.get() shouldBe opened
			scene.tsa.requestedDigests.size shouldBe asked
		}
	}

	test("a signed document with packed objects that ends long before its file is not extended, nor timestamped") {
		val document = sign(packed, PADES_BASELINE_B).shouldBeRight().outputBytes.withLongTail()
		shouldBeWhole(document)
		val asked = scene.tsa.requestedDigests.size

		SignatureLevel.entries.drop(1).forAll { level ->
			extend(document, level).shouldBeLeft() shouldBe ArchivingError.breaksWhenChanged()
		}

		scene.tsa.requestedDigests.size shouldBe asked
	}

	/** This document with a line before it in its file, as a web server's answer has when it is saved whole. */
	fun ByteArray.afterStrayLine(): ByteArray = "HTTP/1.1 200 OK\n".encodeToByteArray() + this

	test("a document with something before its PDF is signed at no level, which it says before it uses the key") {
		val document = plain.afterStrayLine()
		shouldBeWhole(document)
		val opened = scene.tokensOpened.get()

		SignatureLevel.entries.forAll { level ->
			sign(document, level).shouldBeLeft() shouldBe SigningError.bytesBeforePdf()
		}

		scene.tokensOpened.get() shouldBe opened
		SigningError.bytesBeforePdf().message shouldContain "something else comes before it"
	}

	test("a signed document with something before its PDF is not extended, nor timestamped") {
		val document = sign(plain, PADES_BASELINE_B).shouldBeRight().outputBytes.afterStrayLine()
		val asked = scene.tsa.requestedDigests.size

		SignatureLevel.entries.drop(1).forAll { level ->
			extend(document, level).shouldBeLeft() shouldBe ArchivingError.bytesBeforePdf()
		}

		scene.tsa.requestedDigests.size shouldBe asked
	}

	test("the look at a document before it is extended says that something comes before its PDF") {
		val document = sign(plain, PADES_BASELINE_B).shouldBeRight().outputBytes.afterStrayLine()

		val refused = scene.archiving(scene.trusting(scene.signerCa)).getDocumentTimestampInfo(document, config)

		refused.shouldBeLeft() shouldBe ArchivingError.bytesBeforePdf()
	}

	mapOf(
		"plain objects that is cut short" to plain.cutShort(),
		"plain objects that ends long before its file" to plain.withLongTail(),
		"packed objects and a few bytes after its end" to packed.withShortTail(),
		"packed objects and no end-of-file marker" to packed.changed { it.substringBeforeLast("%%EOF") },
		"packed objects and a wrong place for its cross-reference" to
			packed.changed { it.replace(Regex("startxref\n\\d+"), "startxref\n17") },
	).forEach { (what, document) ->
		test("a document with $what is still signed at every level") {
			shouldBeWhole(document)

			SignatureLevel.entries.forAll { level ->
				val signed = sign(document, level).shouldBeRight()
				signed.signatureLevel shouldBe level.name
				shouldBeWhole(signed.outputBytes)
			}
		}
	}

	test("a signed document that an update does not break is still extended to every level") {
		val (ofPlain, ofPacked) = listOf(plain, packed).map { sign(it, PADES_BASELINE_B).shouldBeRight().outputBytes }

		listOf(ofPlain.withLongTail(), ofPacked.withShortTail()).forAll { document ->
			SignatureLevel.entries.drop(1).forAll { level ->
				val extended = extend(document, level).shouldBeRight()
				extended.newSignatureLevel shouldBe level.name
				shouldBeWhole(extended.outputBytes)
			}
		}
	}

	test("a document that no longer opens once it is signed or extended is not handed out, though nobody foresaw it") {
		val signed = sign(packed, PADES_BASELINE_B).shouldBeRight().outputBytes.withLongTail()

		listOf(PADES_BASELINE_B, PADES_BASELINE_T).forAll { level ->
			sign(packed.cutShort(), level, unaware).shouldBeLeft() shouldBe SigningError.breaksWhenChanged()
		}
		extend(signed, PADES_BASELINE_T, unaware).shouldBeLeft() shouldBe ArchivingError.breaksWhenChanged()
	}

	listOf(PADES_BASELINE_B, PADES_BASELINE_T, PADES_BASELINE_LT).forEach { level ->
		mapOf("foreseen" to DocumentInputErrorDetector(), "unforeseen" to unaware).forEach { (how, detector) ->
			test("renewal leaves the file of a ${level.name} document it would break as it is, $how") {
				val document = sign(packed, level).shouldBeRight().outputBytes.withLongTail()
				val file = File(tempdir(), "contract.pdf").apply { writeBytes(document) }
				val trust = scene.trusting(scene.signerCa, scene.timestampCa)
				val asked = scene.tsa.requestedDigests.size
				val renewal = scene.renewing(file) { scene.archiving(trust, configuration = it, detector = detector) }

				val outcome = renewal().shouldNotBeNull().jobs.single().files.single()

				outcome.status shouldBe RenewFileStatus.Status.ERROR
				file.readBytes() shouldBe document
				if (detector !== unaware) {
					outcome.message shouldBe ArchivingError.breaksWhenChanged().message
					scene.tsa.requestedDigests.size shouldBe asked
				}
			}
		}
	}
})
