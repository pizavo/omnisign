package cz.pizavo.omnisign.data.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName

/**
 * Verifies that a [CrossReference] tells of the numbers it has an entry for, and of all of them only when nothing comes
 * before it.
 */
class CrossReferenceTest : FunSpec({

	/** A trailer, or the dictionary of a stream, with [size], [previous] and an [index] if any. */
	fun trailer(size: Long?, previous: Long? = null, index: List<Int>? = null) = COSDictionary().apply {
		size?.let { setLong(COSName.SIZE, it) }
		previous?.let { setLong(COSName.PREV, it) }
		index?.let { values ->
			setItem(COSName.INDEX, COSArray().apply { values.forEach { add(COSInteger.get(it.toLong())) } })
		}
	}

	val unlimited = ObjectMeter(Long.MAX_VALUE)

	/** The numbers up to 12 that the cross-reference in [text] with [trailer] tells of. */
	fun toldIn(text: String, trailer: COSDictionary, meter: ObjectMeter = unlimited): List<Long> =
		CrossReference.of(PdfText(text.encodeToByteArray()), 0, trailer, meter)
			.let { found -> (0L..12L).filter(found::tellsOf) }

	val free = "0000000000 65535 f \n"
	val used = "0000000017 00000 n\r\n"

	test("a table tells of the numbers in its parts, of objects that are there and of those that are gone") {
		toldIn("xref\n3 2\n$used$free 7 1\n$free 9 0\ntrailer\n<</Size 20>>", trailer(20)) shouldBe listOf(3L, 4L, 7L)
		toldIn("xref 5 1 $used 4 1 $used 2 2 $free$used 10 2 $used", trailer(20)) shouldBe listOf(2L, 3L, 4L, 5L, 10L)
		toldIn("xref\ntrailer\n<<>>", trailer(20)) shouldBe emptyList()
	}

	test("a table tells of the entries it has, however many it says there are") {
		toldIn("xref\n3 9\n$used$used\ntrailer", trailer(20)) shouldBe listOf(3L, 4L)
		toldIn("xref\n3 1\n$used$used\ntrailer", trailer(20)) shouldBe listOf(3L, 4L)
		toldIn("xref\n3 x", trailer(20)) shouldBe emptyList()
	}

	test("a stream tells of the numbers in its index, or else of all below its size") {
		val stream = "9 0 obj\n<</Type/XRef>>"

		toldIn(stream, trailer(20, index = listOf(3, 2, 7, 1, 8, 0, 10))) shouldBe listOf(3L, 4L, 7L)
		toldIn(stream, trailer(4, previous = 5)) shouldBe listOf(0L, 1L, 2L, 3L)
		toldIn(stream, trailer(4)) shouldBe (0L..12L).toList()
	}

	test("each part of a table or of an index counts, even without an entry in it") {
		/** What the cross-reference in [text] with [trailer] counts for. */
		fun sizeOf(text: String, trailer: COSDictionary): Long =
			ObjectMeter(Long.MAX_VALUE).also { toldIn(text, trailer, it) }.counted

		sizeOf("xref\n${"5 0\n".repeat(1_000)}trailer", trailer(20)) shouldBe 1_000 * 60
		sizeOf("xref\n${"5 1\n$used".repeat(1_000)}trailer", trailer(20)) shouldBe 1_000 * 60
		sizeOf("9 0 obj", trailer(20, index = List(2_000) { 0 })) shouldBe 1_000 * 60
	}

	test("one that nothing comes before is whole when it tells of every number below its size") {
		/** Whether the table of [count] entries from the number [first] on is whole with [trailer]. */
		fun isWhole(first: Int, count: Int, trailer: COSDictionary): Boolean =
			CrossReference
				.of(PdfText("xref\n$first $count\n${used.repeat(count)}".encodeToByteArray()), 0, trailer, unlimited)
				.isWhole

		isWhole(0, 4, trailer(4)) shouldBe true
		isWhole(0, 4, trailer(3)) shouldBe true
		isWhole(0, 4, trailer(4, previous = 0)) shouldBe true
		isWhole(0, 4, trailer(5)) shouldBe false
		isWhole(1, 4, trailer(5)) shouldBe false
		isWhole(0, 4, trailer(4, previous = 1)) shouldBe false
		isWhole(0, 4, trailer(size = null)) shouldBe false
		isWhole(0, 0, trailer(0)) shouldBe false
	}

	test("the place of one is where its text begins, before which PDFBox accepts blanks") {
		val text = PdfText("ab \r\n\t\u0000\u000Cxref\n0 1\n$free".encodeToByteArray())

		CrossReference.of(text, 2, trailer(1), unlimited).place shouldBe 8
		CrossReference.of(text, 2, trailer(1), unlimited).tellsOf(0) shouldBe true
	}
})
