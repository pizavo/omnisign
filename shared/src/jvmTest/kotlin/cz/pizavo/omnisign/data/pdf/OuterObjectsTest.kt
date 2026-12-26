package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentTooCostlyError
import cz.pizavo.omnisign.data.repository.DocumentWork
import cz.pizavo.omnisign.data.repository.DocumentWorkLimits
import cz.pizavo.omnisign.data.repository.WorkClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [OuterObjects] finds what stands in a file by itself, sound or not, and nothing of what only reads like
 * it inside an object.
 */
class OuterObjectsTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	/** The texts of all that stands in [text] by itself, when the objects in [numbers] are known to be numbers. */
	fun outerIn(text: String, numbers: Map<Long, Long> = emptyMap()): List<String> =
		OuterObjects(PdfText(text.toByteArray(Charsets.ISO_8859_1)), ObjectMeter(Long.MAX_VALUE), numbers::get)
			.map { text.substring(it.place, it.end) }.toList()

	val unlimited = ObjectMeter(Long.MAX_VALUE)
	val sound = "7 0 obj\n<</A 1>>\nendobj"
	val inner = "8 0 obj endobj xref 9 0 obj"

	mapOf(
		"a string" to "5 0 obj\n($inner)\nendobj",
		"a string with brackets in it" to "5 0 obj\n(a (b) \\) \\\\ $inner)\nendobj",
		"a comment" to "5 0 obj %$inner\n<<>>\nendobj",
		"a stream" to "5 0 obj\n<</Length 27>>stream\n$inner\nendstream\nendobj",
		"a stream with its length in front of other entries" to
			"5 0 obj\n<</Length 27/P<</Length 3>>/X[<</Length 4>>]>>\nstream  \r\n$inner\r\nendstream endobj",
		"a stream with its length behind another dictionary" to
			"5 0 obj\n<</P<</X 3>>/Length 27>>stream\n$inner\nendstream\nendobj",
		"a stream whose word for the end stands twice" to
			"5 0 obj\n<</Length 27>>stream\n$inner\nendstream\nendstream\nendobj",
		"an empty stream" to "5 0 obj\n<</Length 0>>stream\nendstream\nendobj",
		"a stream that says nothing of its length" to "5 0 obj\n<</Length1 3>>stream\n7 0 obj\nendstream\nendobj",
		"a stream that says a wrong length" to "5 0 obj\n<</Length 3>>stream\n7 0 obj\nendstream\nendobj",
		"a stream that says it is longer than the file" to
			"5 0 obj\n<</Length 9999999999>>stream\n7 0 obj\nendstream\nendobj",
		"a stream without a word for its end" to "5 0 obj\n<</Length 3>>stream\n7 0 obj\nendobj",
		"a dictionary in others and a text in hexadecimal digits" to "5 0 obj\n<</A<</B<41>>>/C<42>>>\nendobj",
		"names that read like other words" to "5 0 obj\n<</stream 1/endobj/Lengths(a)>>\nendobj",
	).forEach { (what, text) ->
		test("an object with $what goes on to its end, and nothing in it is another") {
			outerIn("%PDF-1.7 6 0 obj\n$text\n$sound\n") shouldBe listOf(text, sound)
		}
	}

	test("the length of a stream may be an object of its own, whose last value need not be the one it had") {
		val stream = "5 0 obj\n<</Length 6 0 R>>stream\n$inner\nendstream\nendobj"
		val lengths = listOf("6 0 obj\n3\nendobj", "6 0 obj\n27\nendobj", "6 0 obj\n(27)\nendobj")

		outerIn("$stream\n$sound", mapOf(6L to 27L)) shouldBe listOf(stream, sound)
		outerIn("$stream\n${lengths.joinToString("\n")}", mapOf(6L to 3L)) shouldBe listOf(stream) + lengths
		outerIn("$stream\n$sound").first() shouldBe "5 0 obj\n<</Length 6 0 R>>stream\n8 0 obj endobj"
	}

	test("the objects that are numbers count once the length of a stream may be one of them") {
		val numbers = (10..109).joinToString("") { "$it 0 obj\n5\nendobj\n" } + "110 0 obj\n[5]\nendobj\n"

		mapOf("<</Length 6 0 R>>" to 100 * 170, "<</Length 0>>" to 0).forEach { (dictionary, size) ->
			val meter = ObjectMeter(Long.MAX_VALUE)
			val text = PdfText("5 0 obj\n${dictionary}stream\nendstream\nendobj\n$numbers".encodeToByteArray())

			OuterObjects(text, meter) { null }.count() shouldBe 102
			meter.counted shouldBe size
		}
	}

	mapOf(
		"an object without a word for its end" to ("5 0 obj\n<<>>\n" to sound),
		"a stream that ends the file" to ("5 0 obj\n<<>>stream\nabcd" to ""),
		"a string that never ends" to ("5 0 obj\n(a(b)\nendobj" to "\n$sound"),
		"an object that a table comes after" to ("5 0 obj\n<<>>\n" to "xref\n0 1\n"),
		"an object that ends the file" to ("5 0 obj\n<</A 1" to ""),
	).forEach { (what, parts) ->
		test("$what ends where something else begins, or with the file") {
			val (broken, rest) = parts

			outerIn(broken + rest).first() shouldBe broken
		}
	}

	test("what stands between the objects is passed over, but for a table and the mark for an end") {
		outerIn(
			"% 4 0 obj\n%%EOF5 0 obj\nendobj startxref 7 xref\n0 1\n 4 0 0 R objects 12345678901 0 obj 6 obj x",
		) shouldBe
			listOf("5 0 obj\nendobj", "xref")
		outerIn("") shouldBe emptyList()
	}

	test("the kind of each object is told by its own entries") {
		/** What [OuterObjects] says of the object that has [content]. */
		fun kindsOf(content: String): List<Boolean> =
			OuterObjects(PdfText("5 0 obj\n$content\nendobj".encodeToByteArray()), unlimited) { null }.single()
				.let { listOf(it.isCrossReference, it.isSignature, it.holdsObjects) }

		kindsOf("<</Type/XRef/W[1 1 1]>>stream\n/ObjStm/ByteRange\nendstream") shouldBe listOf(true, false, false)
		kindsOf("<</Type /ObjStm>>stream\n\nendstream") shouldBe listOf(false, false, true)
		kindsOf("<</Type/Sig/ByteRange[0 1 2 3]>>") shouldBe listOf(false, true, false)
		kindsOf("<</FT/Sig/V<</ByteRange [0 1 2 3]>>>>") shouldBe listOf(false, true, false)
		kindsOf("<</A<</Type/XRef>>/B<</Type/ObjStm>>/XRefStm 5/ByteRanges 5/C(/ByteRange )>>") shouldBe
			listOf(false, false, false)
	}

	test("the beginning of an object tells its number, its generation and the place of its text") {
		val text = PdfText("%\n12\n 3\tobj<<>>endobj".encodeToByteArray())
		val beginning = OuterObjects(text, unlimited) { null }.single().beginning!!

		listOf(beginning.number, beginning.generation, beginning.place, beginning.end).map { it.toLong() } shouldBe
			listOf(12L, 3L, 2L, 11L)
	}

	test("reading a file that never comes to an end of its strings stops when the time is used up") {
		val clock = WorkClock(each = 1.milliseconds)
		val brackets = PdfText(("5 0 obj" + "(".repeat(20_000)).encodeToByteArray())

		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(1.seconds), clock)
				.during { OuterObjects(brackets, unlimited) { null }.count() }
		}
	}
})
