package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentTooCostlyError
import cz.pizavo.omnisign.data.repository.DocumentWork
import cz.pizavo.omnisign.data.repository.DocumentWorkLimits
import cz.pizavo.omnisign.data.repository.WorkClock
import cz.pizavo.omnisign.data.repository.run
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeBetween
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * Verifies that a [CountingParser] finds everything PDFBox makes of a document, wherever the document has it and
 * however it is written, that it ends as soon as there is too much, and that it leaves a document nobody can read to
 * PDFBox.
 */
class CountingParserTest : FunSpec({

	/** What [pdf] counts for. */
	fun sizeOf(pdf: ByteArray): Long =
		ObjectMeter(Long.MAX_VALUE).also { CountingParser(pdf, it).count() }.counted

	/** Whether the count of [pdf] is given up on at [limit] bytes, before it takes any longer than that needs. */
	fun isRefused(pdf: ByteArray, limit: Long): Boolean {
		val count = FutureTask { runCatching { CountingParser(pdf, ObjectMeter(limit)).count() } }
		thread(isDaemon = true) { count.run() }
		return count.get(30, TimeUnit.SECONDS).exceptionOrNull() is ObjectsTooLargeException
	}

	/** An array of [MANY] empty arrays, which PDFBox takes 80 bytes each for. */
	val arrays = "[" + "[]".repeat(MANY) + "]"
	val inArrays = MANY * 80L

	test("entries of a cross-reference table count, also those that take no bytes and those of an earlier table") {
		listOf(0, 1).forEach { width ->
			withClue(width) {
				sizeOf(HandwrittenPdf.entries(MANY, width)).shouldBeBetween(MANY * 90L, MANY * 91L)
			}
		}
		sizeOf(HandwrittenPdf.entries(MANY, width = 1, tables = 5))
			.shouldBeBetween(MANY * 5 * 90L, MANY * 5 * 91L)
		isRefused(HandwrittenPdf.entries(300_000, width = 0), limit = 10_000_000) shouldBe true
	}

	test("an object that nothing names counts for its place, which PDFBox keeps when it searches the file") {
		val objects = (10 until 10 + MANY)
		val unnamed = HandwrittenPdf(*objects.map { it to "" }.toTypedArray()).plain(unlisted = objects.toSet())

		sizeOf(unnamed).shouldBeBetween(MANY * 90L, MANY * 90L + 10_000)
		sizeOf("%PDF-1.7 obj endobj obj\tobj oobj obobj o bj ob\nobj".encodeToByteArray()) shouldBe 4 * 90
	}

	test("the objects a document has but lists nowhere are told from those it does not have") {
		/** The numbers of the objects that [pdf] refers to, but does not list: those it has, and those it has not. */
		fun unlistedIn(pdf: ByteArray): Pair<Set<Long>, Set<Long>> =
			CountingParser(pdf, ObjectMeter(Long.MAX_VALUE)).count().run {
				found.mapTo(mutableSetOf()) { it.number } to missing.mapTo(mutableSetOf()) { it.number }
			}

		val pdf = HandwrittenPdf(
			3 to "<</Type/Page/Parent 2 0 R/A 5 0 R/B 6 0 R/C 7 0 R/D 20 0 R>>",
			5 to "<</T(a)>>", 6 to "null", 8 to "<<>>",
		)

		unlistedIn(pdf.plain()) shouldBe (emptySet<Long>() to setOf(7L, 20L))
		unlistedIn(pdf.plain(unlisted = setOf(5, 6, 8))) shouldBe (setOf(5L) to setOf(6L, 7L, 20L))
		unlistedIn(pdf.packed(renamed = 8 to 20)) shouldBe (setOf(20L) to setOf(7L))
		unlistedIn("%PDF-1.7".encodeToByteArray()) shouldBe (emptySet<Long>() to emptySet())
	}

	test("objects count alike on their own, in a stream of objects, and where the table names no place for them") {
		val pdf = HandwrittenPdf(3 to "<</Type/Page/Parent 2 0 R/X 5 0 R>>", 5 to arrays)

		mapOf(
			"on their own" to pdf.plain(),
			"in a stream" to pdf.packed(),
			"in a stream of their own" to pdf.packed(apart = setOf(5)),
			"named by a reference only" to pdf.plain(unlisted = setOf(5)),
			"without a table" to pdf.plain().let { it.copyOf(it.size - 30) },
		).forEach { (how, document) ->
			withClue(how) { sizeOf(document).shouldBeBetween(inArrays, inArrays + 200_000) }
		}
		sizeOf(HandwrittenPdf(5 to "[]").plain()) shouldBeLessThan 10_000
	}

	test("an object that a reference names counts also when it is nowhere, once for each number") {
		/** What a list of 1,000 references counts for, the numbers of which [number] gives. */
		fun sizeOfReferences(number: (Int) -> Int) =
			sizeOf(HandwrittenPdf(5 to "[${List(1_000) { "${number(it)} 0 R" }.joinToString(" ")}]").plain())

		(sizeOfReferences { 1_000 + it } - sizeOfReferences { 1_000 }) shouldBe 999 * 130L
	}

	test("an object counts once more for each object that holds it in the file") {
		val texts = HandwrittenPdf(5 to HandwrittenPdf.nested(100, "[]".repeat(100)))

		sizeOf(texts.plain()) shouldBeGreaterThan 100 * 100 * 80
	}

	test("each object in a stream counts, also when the stream says there are more than there are") {
		val many = Array(1000) { 10 + it to "0" }

		sizeOf(HandwrittenPdf(*many).packed()) shouldBeGreaterThan 1000 * (90 + 240 + 160)
		sizeOf(HandwrittenPdf(5 to "<</First 0/N 1000000/Length 0>>stream\n\nendstream").plain())
			.shouldBeBetween(160_000_000, 160_010_000)
		sizeOf(HandwrittenPdf(5 to "<</First 0/N -1000000/Length 0>>stream\n\nendstream").plain()) shouldBeLessThan
			10_000
	}

	test("the objects in a stream count twice when PDFBox reads it again for one that it lacks") {
		/** The document with [arrays] in its stream of objects, which [lacking] are meant to be in too. */
		fun document(lacking: Set<Int> = emptySet()) = HandwrittenPdf(5 to arrays).packed(lacking = lacking)
		val once = sizeOf(document())

		once.shouldBeBetween(inArrays, inArrays + 200_000)
		sizeOf(document(lacking = setOf(9))).shouldBeBetween(once + inArrays, once + inArrays + 200_000)
		sizeOf(document(lacking = (10..60).toSet())).shouldBeBetween(once + inArrays, once + inArrays + 250_000)
		sizeOf(HandwrittenPdf(5 to arrays).packed(lacking = setOf(9), apart = setOf(5)))
			.shouldBeBetween(once, once + 200_000)
		sizeOf(HandwrittenPdf(5 to arrays, 7 to "0").packed(lacking = setOf(20), apart = setOf(1, 2, 3, 5)))
			.shouldBeBetween(once, once + 200_000)
	}

	test("the objects in a stream that has two with the same number count twice, as PDFBox may find neither") {
		val double = HandwrittenPdf(5 to arrays, 6 to "0")

		sizeOf(double.packed(renamed = 6 to 5)).shouldBeBetween(2 * inArrays, 2 * inArrays + 300_000)
		sizeOf(double.packed()).shouldBeBetween(inArrays, inArrays + 200_000)
	}

	test("each name counts once with its length, and each text") {
		val name = "/" + "N".repeat(50_000)
		val text = "[(${"a".repeat(50_000)})]"

		sizeOf(HandwrittenPdf(5 to "[$name $name]").plain()).shouldBeBetween(50_140, 60_000)
		sizeOf(HandwrittenPdf(5 to "[$name $name]").packed()).shouldBeBetween(50_140, 70_000)
		sizeOf(HandwrittenPdf(5 to text, 6 to text).plain()).shouldBeBetween(100_096, 110_000)
	}

	test("a text that signatures share counts for each of them") {
		val signature = "<</ByteRange[0 1 2 3]/Contents 4 0 R>>"
		val text = 4 to "(" + "a".repeat(5_000) + ")"

		sizeOf(HandwrittenPdf(text, *Array(10) { 10 + it to signature }).packed())
			.shouldBeBetween(10 * 4 * 5_000, 10 * 4 * 5_000 + 30_000)
	}

	test("the objects of an encrypted document count as in one that is not, and its streams as copies") {
		/** A document with arrays and [streams] streams of 10,000 bytes, which [password] opens. */
		fun document(streams: Int, password: String? = null): ByteArray = PDDocument().use { document ->
			document.addPage(PDPage())
			val catalog = document.documentCatalog.cosObject
			catalog.setItem("X", COSArray(List(MANY) { COSArray(listOf(COSString("text"))) }))
			catalog.setItem("Y", COSArray(List(streams) {
				document.document.createCOSStream().apply { createOutputStream().use { it.write(ByteArray(10_000)) } }
			}))
			password?.let { document.protect(StandardProtectionPolicy("owner", it, AccessPermission())) }
			ByteArrayOutputStream().also { document.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
		}
		val open = sizeOf(document(streams = 0))

		open shouldBeGreaterThan MANY * 190L
		sizeOf(document(streams = 0, password = "")).shouldBeBetween(open, open + 20_000)
		sizeOf(document(streams = 10, password = "")).shouldBeBetween(open + 140_000, open + 180_000)
		sizeOf(document(streams = 0, password = "secret")) shouldBeLessThan 20_000
	}

	test("honest documents of any kind count for no more than they may") {
		val elements = Array(3_000) {
			10 + it to "<</Type/StructElem/S/Span/P 4 0 R/K[$it]/Pg 3 0 R/A<</O/Layout/TextAlign/Justify>>>>"
		}
		val fields = Array(3_000) {
			10 + it to "<</Type/Annot/Subtype/Widget/FT/Tx/T(Field $it)/V(Value $it)/Rect[56.7 9.25 99.1 2.5]/P 3 0 R>>"
		}
		val references = List(3_000) { "${10 + it} 0 R" }.joinToString(" ")

		listOf(
			HandwrittenPdf(4 to "<</Type/StructTreeRoot/K[$references]>>", *elements),
			HandwrittenPdf(3 to "<</Type/Page/Parent 2 0 R/Annots[$references]>>", *fields),
		).flatMap { listOf(it.plain(), it.packed()) }.forEach { document ->
			withClue(document.size) {
				sizeOf(document) shouldBeLessThan 1024L * 1024 + 128L * document.size
				Loader.loadPDF(document).use { it.numberOfPages shouldBe 1 }
			}
		}
	}

	test("a document that nobody can read counts for nothing worth speaking of") {
		listOf(ByteArray(0), "no document".encodeToByteArray(), "%PDF-1.7\n%%EOF".encodeToByteArray()).forEach {
			sizeOf(it) shouldBeLessThan 1_000
		}
	}

	test("an overflow of the stack while a document is read is an error, not the end of the count") {
		var looks = 0
		val overflowing = DocumentWork(DocumentWorkLimits(Duration.INFINITE)) {
			if (++looks == 2) throw StackOverflowError()
			Duration.ZERO
		}

		shouldThrow<StackOverflowError> {
			overflowing.run { sizeOf(HandwrittenPdf(5 to " ".repeat(10_000) + "[]").plain()) }
		}
		looks shouldBe 3
	}

	test("the count asks for the computing time also where it comes to no object") {
		val spaces = HandwrittenPdf(5 to " ".repeat(10_000) + "[]").plain()

		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { sizeOf(spaces) }
		}
	}
}) {
	private companion object {
		const val MANY = 20_000
	}
}
