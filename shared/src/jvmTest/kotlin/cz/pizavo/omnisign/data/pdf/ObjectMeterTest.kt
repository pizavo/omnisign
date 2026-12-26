package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentTooCostlyError
import cz.pizavo.omnisign.data.repository.DocumentWork
import cz.pizavo.omnisign.data.repository.DocumentWorkLimits
import cz.pizavo.omnisign.data.repository.WorkClock
import cz.pizavo.omnisign.data.repository.run
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSString
import kotlin.time.Duration

/**
 * Verifies what an [ObjectMeter] takes the objects of a document for, that it ends the count as soon as they are more
 * than there may be, and that it asks for the computing time of the document.
 */
class ObjectMeterTest : FunSpec({

	/** What [item] counts for. */
	fun sizeOf(item: COSBase?): Long = ObjectMeter(Long.MAX_VALUE).apply { add(item) }.counted

	/** An array of [items]. */
	fun array(vararg items: COSBase) = COSArray(items.toList())

	/** A dictionary with [entries] entries. */
	fun dictionary(entries: Int) = COSDictionary().apply {
		repeat(entries) { setItem(COSName.getPDFName("K$it"), COSInteger.ZERO) }
	}

	test("an object counts for what it takes besides the objects in it, which are counted by themselves") {
		listOf<Pair<COSBase?, Long>>(
			array() to 80,
			array(COSInteger.ZERO) to 80 + 56 + 6,
			array(COSInteger.ZERO, COSName.A, dictionary(9)) to 80 + 56 + 3 * 6,
			array(COSNull.NULL, COSObject(COSInteger.ZERO, COSObjectKey(1, 0))) to 80 + 56 + 2 * (6 + 100),
			dictionary(0) to 216,
			dictionary(3) to 216 + 3 * 48,
			COSString("") to 48,
			COSString("ten bytes!") to 48 + 10,
			COSFloat(0.5f) to 80,
			COSInteger.get(257) to 32,
			COSInteger.get(-101) to 32,
			COSInteger.get(256) to 0,
			COSInteger.get(-100) to 0,
			COSName.A to 0,
			null to 0,
		).forEach { (item, size) ->
			withClue(item) { sizeOf(item) shouldBe size }
		}
	}

	test("a stream that DSS reads counts for its copies and a bit more") {
		ObjectMeter(Long.MAX_VALUE).apply { addStream(1_000, copies = 3) }.counted shouldBe 6_144 + 3_000
	}

	test("a stream in the file counts for its data only when they are decrypted") {
		mapOf(false to 150L, true to 150L + 4_096 + 1_000).forEach { (isDecrypted, size) ->
			ObjectMeter(Long.MAX_VALUE).apply { addStream(1_000, isDecrypted) }.counted shouldBe size
		}
	}

	test("a name counts for its bytes and a bit more") {
		ObjectMeter(Long.MAX_VALUE).apply { addName(COSName.getPDFName("Ten.bytes!")) }.counted shouldBe 140 + 10
	}

	test("a stream of objects counts for as many as it says there are, once it says where the first one is") {
		/** What a stream counts for that says it has [objects] objects, the first of which is at [first]. */
		fun sizeOfPacked(objects: Int?, first: Int?): Long = ObjectMeter(Long.MAX_VALUE).apply {
			addPacked(
				COSDictionary().apply {
					objects?.let { setInt(COSName.N, it) }
					first?.let { setInt(COSName.FIRST, it) }
				},
			)
		}.counted

		sizeOfPacked(objects = 3, first = 0) shouldBe 3 * 160
		sizeOfPacked(Int.MAX_VALUE, first = 9) shouldBe Int.MAX_VALUE * 160L
		sizeOfPacked(objects = -3, first = 9) shouldBe 0
		sizeOfPacked(objects = null, first = 9) shouldBe 0
		sizeOfPacked(objects = 3, first = null) shouldBe 0
	}

	test("the count ends as soon as there is more than there may be") {
		val meter = ObjectMeter(limit = 100)

		meter.add(60)
		meter.add(40)
		meter.isFull shouldBe false
		shouldThrow<ObjectsTooLargeException> { meter.add(1) }
		meter.isFull shouldBe true
		shouldThrow<ObjectsTooLargeException> { meter.add(null) }
	}

	test("every object counts towards the computing time of the document") {
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run {
				val meter = ObjectMeter(Long.MAX_VALUE)
				repeat(256) { meter.add(COSName.A) }
			}
		}
	}
})
