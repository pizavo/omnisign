package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentOperations
import cz.pizavo.omnisign.data.repository.DocumentTooCostlyError
import cz.pizavo.omnisign.data.repository.DocumentWork
import cz.pizavo.omnisign.data.repository.DocumentWorkLimits
import cz.pizavo.omnisign.data.repository.DssServiceFactory
import cz.pizavo.omnisign.data.repository.LoopbackPki
import cz.pizavo.omnisign.data.repository.run
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that the comparison of the pages ends when the computing time of the document is used up, wherever it is
 * then, for documents that share what takes long to read among many annotations or streams.
 *
 * Each kind of document is compared with a clock that shows no time until the comparison is in the step under test, so
 * that a check anywhere else does not help. Then each is signed and validated with a real clock and a short limit.
 */
class CostlyPagesTest : FunSpec({

	/** A page with [entries]. */
	fun page(entries: String) = 3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]$entries>>"

	/** The entry of a page that names the annotation 5 again and again, [annotations] times. */
	fun sharing(annotations: Int) = "/Annots[${"5 0 R ".repeat(annotations)}]"

	/** A document in which each of [annotations] has the same look, whose dictionary holds [references] references. */
	fun sharedLook(annotations: Int, references: Int): ByteArray = HandwrittenPdf(
		page(sharing(annotations)),
		5 to "<</Type/Annot/Subtype/Stamp/Rect[10 10 60 30]/AP<</N 6 0 R>>>>",
		6 to "<</Type/XObject/Subtype/Form/X 7 0 R/Length 1>>stream\n0\nendstream",
		7 to "[${"8 0 R ".repeat(references)}]",
		8 to "[]",
	).plain()

	/** A document whose page is drawn from [streams], each of which begins in the one before it and ends with it. */
	fun sharedData(streams: Int, size: Int): ByteArray {
		val numbers = 10_000 until 10_000 + streams

		/** What comes before the data of a stream with [length] bytes. */
		fun beginning(length: Int) = "<</Length ${length.toString().padStart(10, '0')}>>stream\n"

		val each = "10000 0 obj\n".length + beginning(0).length
		val text = numbers.mapIndexed { index, number ->
			(if (index == 0) "" else "$number 0 obj\n") + beginning((streams - 1 - index) * each + size)
		}.joinToString("") + "a".repeat(size) + "\nendstream"
		return HandwrittenPdf(
			page("/Contents[${numbers.joinToString(" ") { "$it 0 R" }}]"), numbers.first to text,
		).plain()
	}

	/** A document in which each of [annotations] shows the same field, which has [fields] above it. */
	fun sharedFields(annotations: Int, fields: Int): ByteArray {
		val chain = Array(fields) { 10 + it to if (it == fields - 1) "<<>>" else "<</Parent ${11 + it} 0 R>>" }
		return HandwrittenPdf(
			page(sharing(annotations)),
			5 to "<</Type/Annot/Subtype/Widget/Rect[10 10 60 30]/Parent 10 0 R>>",
			*chain,
		).plain()
	}

	/** A document in which each of [annotations] is the same, which [fields] fields list, one through the other. */
	fun sharedListing(annotations: Int, fields: Int): ByteArray {
		val chain = Array(fields) { 10 + it to "<</Kids[${if (it == fields - 1) 5 else 11 + it} 0 R]>>" }
		return HandwrittenPdf(
			1 to "<</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[10 0 R]>>>>",
			page(sharing(annotations)), 5 to "<</Type/Annot/Subtype/Widget/Rect[10 10 60 30]>>", *chain,
		).plain()
	}

	/** A document of [pages] pages that have [parts] parts of the page tree above them, which none names below it. */
	fun sharedTree(pages: Int, parts: Int): ByteArray {
		val chain = Array(parts) { 10 + it to if (it == parts - 1) "<<>>" else "<</Parent ${11 + it} 0 R>>" }
		val numbers = 10 + parts until 10 + parts + pages
		return HandwrittenPdf(
			2 to "<</Type/Pages/Kids[${numbers.joinToString(" ") { "$it 0 R" }}]/Count $pages>>",
			*chain, *numbers.map { it to "<</Type/Page/Parent 10 0 R/MediaBox[0 0 9 9]>>" }.toTypedArray(),
		).plain()
	}

	/** A document in which each of [annotations] has the same looks for [states] states, all of which are blank. */
	fun sharedStates(annotations: Int, states: Int): ByteArray = HandwrittenPdf(
		page(sharing(annotations)),
		5 to "<</Type/Annot/Subtype/Widget/Rect[10 10 60 30]/AP<</N 6 0 R>>>>",
		6 to "<<${(1..states).joinToString("") { "/S$it 7 0 R" }}>>",
		7 to "<</Type/XObject/Subtype/Form/Length 0>>stream\n\nendstream",
	).plain()

	/** Compare [document] with itself within [work]. */
	fun compare(document: ByteArray, work: DocumentWork) = work.run {
		val (signed, final) = List(2) { PdfBoxDocumentReader(InMemoryDocument(document)) }
		signed.use { final.use { PageComparison().getVisualDifferences(signed, final) } }
	}

	/** A clock that shows a time past every limit once the comparison is in [step], a method given with its class. */
	fun clockFor(step: String): () -> Duration = {
		val steps = Thread.currentThread().stackTrace.map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
		if (step in steps) 1.hours else Duration.ZERO
	}

	mapOf(
		"objects that many annotations share" to
			(sharedLook(annotations = 2, references = 1_000) to "Fingerprints.add"),
		"streams that share their data" to (sharedData(streams = 3, size = 1_500_000) to "Fingerprints.contentsOf"),
		"fields above many annotations" to
			(sharedFields(annotations = 2, fields = 1_000) to "FormField.levels"),
		"fields that list many annotations" to
			(sharedListing(annotations = 2, fields = 1_000) to "FieldTree.above"),
		"parts of the page tree above many pages" to
			(sharedTree(pages = 2, parts = 1_000) to "PageFingerprints.inherited"),
		"looks that show nothing" to (sharedStates(annotations = 2, states = 1_000) to "ShownLookKt.otherLooks"),
	).forEach { (what, case) ->
		val (document, step) = case
		test("$what end the comparison in $step") {
			compare(document, DocumentWork(DocumentWorkLimits(1.minutes)) { Duration.ZERO }).shouldBeEmpty()
			shouldThrow<DocumentTooCostlyError> {
				compare(document, DocumentWork(DocumentWorkLimits(1.minutes), clockFor(step)))
			}
		}
	}

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val signer = pki.issue("signer", pki.root("root"))
	val factory = DssServiceFactory(mockk(relaxed = true))
	val trusted = FileTrustStore(tempdir().toPath())
	val directory = tempdir()

	/** The report on [document], signed, within [limit] of computing time, or `null` when it takes over a minute. */
	fun report(document: ByteArray, limit: Duration): OperationResult<ValidationReport>? {
		val signed = pki.signedPdf(signer, document = document)
		val operations = DocumentOperations(factory, trusted, directory, workLimits = DocumentWorkLimits(limit))
		val validation = FutureTask { runBlocking { operations.validate(signed) } }
		thread(isDaemon = true) { validation.run() }
		return runCatching { validation.get(1, TimeUnit.MINUTES) }.getOrNull()
	}

	mapOf<String, (Int) -> ByteArray>(
		"objects that many annotations share" to { sharedLook(annotations = 10 * it, references = 5_000) },
		"streams that share their data" to { sharedData(streams = 20 * it, size = 4_000_000) },
		"fields above many annotations" to { sharedFields(annotations = 5_000, fields = 40 * it) },
		"fields that list many annotations" to { sharedListing(annotations = 5_000, fields = 40 * it) },
		"parts of the page tree above many pages" to { sharedTree(pages = 5_000, parts = 40 * it) },
	).forEach { (what, document) ->
		test("a document with $what is refused as too costly to validate") {
			withClue("few") {
				report(document(1), 1.minutes).shouldNotBeNull().shouldBeRight().signatures shouldHaveSize 1
			}
			withClue("many") {
				report(document(500), 2.seconds).shouldNotBeNull().shouldBeLeft()
					.shouldBeInstanceOf<ValidationError.DocumentTooCostly>()
			}
		}
	}
})
