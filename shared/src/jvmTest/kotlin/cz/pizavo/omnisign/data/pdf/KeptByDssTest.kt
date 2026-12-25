package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSString

/**
 * Verifies that [KeptByDss] counts every copy DSS makes of a text in a document, however many signatures, fields and
 * annotations share it, none of what DSS does not copy, and as many pages as the document says it has.
 */
class KeptByDssTest : FunSpec({

	/** A dictionary with [entries]. */
	fun dictionary(vararg entries: Pair<String, COSBase>) = COSDictionary().apply {
		entries.forEach { (key, value) -> setItem(COSName.getPDFName(key), value) }
	}

	/** An array of [items]. */
	fun array(vararg items: COSBase) = COSArray(items.toList())

	/** [item] behind a reference. */
	fun reference(item: COSBase) = COSObject(item, COSObjectKey(9, 0))

	/** What DSS makes of [items] counts for. */
	fun sizeOf(vararg items: COSBase): Long {
		val meter = ObjectMeter(Long.MAX_VALUE)
		KeptByDss(meter).apply { items.forEach(::note) }.run { sources.forEach(::count) }
		return meter.counted
	}

	val text = COSString("a".repeat(100))
	val copy = 64L + 4 * 100
	val ranges = "ByteRange" to array()

	test("a text that several signatures share counts for each of them") {
		val signatures = List(3) { dictionary(ranges, "Contents" to reference(text)) }

		sizeOf(*signatures.toTypedArray()) shouldBe 3 * copy
	}

	test("every text of a signature that DSS copies counts, wherever it is, and no other") {
		val fields = reference(array(text, reference(text), COSInteger.ZERO))
		val lock = dictionary("TransformParams" to reference(dictionary("Fields" to fields)))
		val whole = dictionary("Data" to reference(dictionary("X" to text)))
		val signer = arrayOf("Name" to text, "Reason" to text, "Location" to reference(text), "ContactInfo" to text)

		listOf(
			Triple("the signed data", dictionary(ranges, "Contents" to text), 1),
			Triple("what tells of the signer", dictionary(ranges, *signer), 4),
			Triple("the names of the fields it locks", dictionary(ranges, "Reference" to array(lock)), 2),
			Triple("the document it refers to", dictionary(ranges, "Reference" to array(whole)), 0),
			Triple("what DSS does not read", dictionary(ranges, "X" to text, "T" to text), 0),
			Triple("nothing", dictionary(ranges), 0),
			Triple("a page", dictionary("Contents" to text), 0),
		).forEach { (what, signature, copies) ->
			withClue(what) { sizeOf(signature) shouldBe copies * copy }
		}
	}

	test("objects that hold each other in a loop are gone through once") {
		val loop = array(text)
		loop.add(reference(loop))
		val parameters = dictionary("Fields" to loop)
		parameters.setItem(COSName.PARENT, reference(parameters))

		sizeOf(dictionary(ranges, "Reference" to array(parameters))) shouldBe copy
	}

	test("the name of a field with a value counts, and that of an annotation each time a page names it") {
		val annotation = dictionary("T" to text)

		sizeOf(dictionary("V" to COSInteger.ZERO, "T" to reference(text))) shouldBe copy
		sizeOf(dictionary("T" to text)) shouldBe 0
		sizeOf(dictionary("Annots" to array(reference(annotation), annotation, COSInteger.ZERO))) shouldBe 2 * copy
		sizeOf(dictionary("Annots" to reference(array(annotation)))) shouldBe copy
		sizeOf(dictionary("Annots" to array(dictionary()))) shouldBe 0
	}

	test("the pages count that the document says it has, however few there are") {
		/** What a document counts for that says it has [count] pages. */
		fun sizeOfPages(count: Long) =
			sizeOf(dictionary("Pages" to reference(dictionary("Count" to COSInteger.get(count)))))

		sizeOfPages(1_000) shouldBe 256_000
		sizeOfPages(-1_000) shouldBe 0
		sizeOf(dictionary("Pages" to dictionary())) shouldBe 0
		sizeOf(dictionary("Count" to COSInteger.get(1_000))) shouldBe 0
	}

	test("only what DSS makes something of is noted") {
		val signature = dictionary(ranges)
		val kept = KeptByDss(ObjectMeter(100))

		listOf(null, text, array(signature), dictionary("T" to text)).forEach(kept::note)
		kept.sources.shouldBeEmpty()
		kept.note(signature)
		kept.sources shouldContainExactly listOf(signature)
		shouldThrow<ObjectsTooLargeException> { kept.count(dictionary(ranges, "Name" to text)) }
	}
})
