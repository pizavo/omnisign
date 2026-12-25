package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSBoolean
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInputStream
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.filter.DecodeOptions
import org.apache.pdfbox.io.RandomAccessRead
import java.io.InputStream

/**
 * Verifies that [Fingerprints] gives objects that hold and refer to the same one fingerprint and any others another,
 * and that it unpacks no stream for that.
 */
class FingerprintsTest : FunSpec({

	/** The name [text] stands for in a PDF. */
	fun name(text: String): COSName = COSName.getPDFName(text)

	/** A dictionary with [entries], in that order. */
	fun dictionary(vararg entries: Pair<String, COSBase>) = COSDictionary().apply {
		entries.forEach { (key, value) -> setItem(name(key), value) }
	}

	/** A stream that holds [content] and cannot be unpacked. */
	fun stream(content: String, vararg entries: Pair<String, COSBase>): COSStream = object : COSStream() {
		override fun createInputStream(options: DecodeOptions?): COSInputStream = error("unpacked")

		override fun createView(): RandomAccessRead = error("unpacked")
	}.apply {
		createRawOutputStream().use { it.write(content.encodeToByteArray()) }
		entries.forEach { (key, value) -> setItem(name(key), value) }
	}

	/** The fingerprint of [items], where the layers are shown or not as [shown] says. */
	fun fingerprint(vararg items: COSBase?, shown: Boolean = true): String = Fingerprints { shown }.of(*items)

	/** A page that holds [content] and draws from [resources]. */
	fun page(content: String, resources: COSBase) = dictionary("Contents" to name(content), "Resources" to resources)

	test("objects that hold the same have the same fingerprint, whatever their order and their numbers") {
		val one = COSInteger.get(1)
		val pairs = listOf(
			dictionary("A" to one, "B" to name("X")) to dictionary("B" to name("X"), "A" to one),
			dictionary("A" to stream("abc")) to dictionary("A" to COSObject(stream("abc"))),
			COSArray(listOf(one, COSObject(one))) to COSArray(listOf(COSObject(one), one)),
			COSString("a") to COSString("a"),
		)

		pairs.forEach { (first, second) ->
			withClue(first) { fingerprint(first) shouldBe fingerprint(second) }
		}
	}

	test("a page or a field that is named counts by its number only in what belongs to an annotation") {
		/** An action of a [kind] that names the object with [number], which holds [content], under [key]. */
		fun naming(content: String, number: Long = 7, key: String = "D", kind: String = "GoTo") =
			dictionary("S" to name(kind), key to COSObject(dictionary("X" to name(content)), COSObjectKey(number, 0)))

		/** The fingerprint of [part] as an annotation. */
		fun part(part: COSDictionary) = Fingerprints { true }.ofPart(part)

		listOf("D" to "GoTo", "T" to "Hide", "TA" to "GoTo3DView", "B" to "Thread").forEach { (key, kind) ->
			part(naming("a", key = key, kind = kind)) shouldBe part(naming("b", key = key, kind = kind))
			part(naming("a", key = key, kind = kind)) shouldNotBe part(naming("a", number = 8, key = key, kind = kind))
		}
		listOf("JS" to "JavaScript", "T" to "GoToE", "B" to "GoToE").forEach { (key, kind) ->
			part(naming("a", key = key, kind = kind)) shouldNotBe part(naming("b", key = key, kind = kind))
		}
		fingerprint(naming("a")) shouldNotBe fingerprint(naming("b"))
		fingerprint(dictionary("X" to naming("a"))) shouldNotBe fingerprint(dictionary("X" to naming("b")))
		Fingerprints { true }.ofResource(naming("a")) shouldNotBe Fingerprints { true }.ofResource(naming("b"))
	}

	test("objects that differ in anything have different fingerprints") {
		val items = listOf(
			null, name("A"), name("B"), COSString("A"), COSString("/A"), COSString("5"), COSString("["), COSString("("),
			COSInteger.get(5), COSInteger.get(6), COSFloat(5f), COSFloat(5.5f), COSBoolean.TRUE, COSBoolean.FALSE,
			COSArray(), COSArray(listOf(COSArray())), COSArray(listOf(name("A"))),
			COSArray(listOf(name("A"), name("B"))), COSArray(listOf(name("B"), name("A"))),
			COSArray(listOf(COSArray(listOf(name("A"))), name("B"))),
			dictionary(), dictionary("A" to name("A")), dictionary("B" to name("A")), dictionary("A" to name("B")),
			dictionary("A" to dictionary("A" to name("A"))), dictionary("A" to dictionary(), "B" to name("A")),
			stream(""), stream("abc"), stream("abd"), stream("abc", "A" to name("A")), COSStream(),
			dictionary("A" to stream("abc")), dictionary("A" to stream("x".repeat(20_000))),
			dictionary("A" to stream("x".repeat(20_001))),
		)

		items.map { fingerprint(it) }.shouldBeUnique()
		fingerprint(COSNull.NULL) shouldNotBe fingerprint(name("null"))
		fingerprint(name("A"), name("B")) shouldNotBe fingerprint(name("A/B"))
		fingerprint(name("A"), name("B")) shouldNotBe fingerprint(name("B"), name("A"))
	}

	test("a number is told apart by its value, and by how it is written when that is not how a PDF has it") {
		/** The fingerprint of what PDFBox reads [text] as. */
		fun number(text: String) = fingerprint(COSNumber.get(text))

		listOf("0.5", "0.50", ".5", "+.5", "+0.5", "00.5").map(::number).toSet() shouldHaveSize 1
		listOf("-5.0", "-5.").map(::number).toSet() shouldHaveSize 1
		mapOf("100.0" to "1e2", "10000000000.0" to "1.0E10", "0.001" to "1e-3", "0.01" to "1.e-2").forEach {
			withClue(it) {
				COSNumber.get(it.key).floatValue() shouldBe COSNumber.get(it.value).floatValue()
				number(it.key) shouldNotBe number(it.value)
				number(it.value) shouldBe number(it.value)
			}
		}
	}

	test("names of different bytes are told apart, even if they read the same") {
		val (latin, unicode) = listOf(byteArrayOf(0xE9.toByte()), "\u00e9".encodeToByteArray()).map(COSName::getPDFName)

		/** A dictionary with the two names as its keys, in the order in which the document has them, and [values]. */
		fun both(vararg values: String) = COSDictionary().apply {
			listOf(latin, unicode).zip(values).forEach { (key, value) -> setItem(key, name(value)) }
		}

		/** The same as [both] makes of the values [first] and [second], written the other way round. */
		fun turned(first: String, second: String) = COSDictionary().apply {
			setItem(unicode, name(second))
			setItem(latin, name(first))
		}

		latin.name shouldBe unicode.name
		fingerprint(latin) shouldNotBe fingerprint(unicode)
		listOf(latin, unicode).map { key ->
			listOf(
				COSDictionary().apply { setItem(key, name("A")) },
				page("A", COSDictionary().apply { setItem(key, dictionary("F" to dictionary())) }),
				page("A", dictionary("Font" to COSDictionary().apply { setItem(key, dictionary()) })),
			).map { fingerprint(it) }
		}.let { (first, second) -> first.zip(second).forEach { (one, other) -> one shouldNotBe other } }
		fingerprint(both("A", "B")) shouldNotBe fingerprint(both("B", "A"))
		fingerprint(both("A", "B")) shouldBe fingerprint(turned("A", "B"))
	}

	test("objects that hold the same in another order of depth have different fingerprints") {
		val list = COSArray(listOf(name("A")))
		val entries = dictionary("A" to name("B"))

		listOf(
			COSArray(listOf(COSArray(listOf(name("A"), name("B"))))),
			COSArray(listOf(COSArray(listOf(name("A"))), name("B"))),
			COSArray(listOf(name("A"), COSArray(listOf(name("B"))))),
			dictionary("A" to dictionary("B" to name("A"))),
			dictionary("A" to dictionary(), "B" to name("A")),
			COSArray(listOf(name("A"), name("B"), dictionary())),
			COSArray(listOf(entries)),
			COSArray(listOf(entries, entries)),
			COSArray(listOf(list)),
			COSArray(listOf(list, list)),
		).map { fingerprint(it) }.shouldBeUnique()
	}

	test("an object that is met again is told apart from every other one that was met") {
		/** An object of each kind that others can refer to, which holds [content]. */
		fun items(content: String) = listOf(
			dictionary("Name" to name(content)), COSArray(listOf(name(content))), stream(content),
		)

		/** A dictionary and an array of the two objects of [kind], the third place taken by the one at [third]. */
		fun holders(kind: Int, third: Int): List<COSBase> {
			val both = listOf("X", "Y").map { COSObject(items(it)[kind]) }
			val (first, second) = both
			return listOf(
				dictionary("A" to first, "B" to second, "C" to both[third]),
				COSArray(listOf(first, second, both[third])),
			)
		}

		items("").indices.forEach { kind ->
			withClue(kind) {
				holders(kind, third = 0).zip(holders(kind, third = 0)).forEach { (first, second) ->
					fingerprint(first) shouldBe fingerprint(second)
				}
				holders(kind, third = 0).zip(holders(kind, third = 1)).forEach { (first, second) ->
					fingerprint(first) shouldNotBe fingerprint(second)
				}
			}
		}
	}

	test("objects that refer to each other are read once") {
		/** A dictionary that refers to itself, past an array, and holds [content]. */
		fun circle(content: String) = dictionary("A" to name(content)).apply {
			setItem(name("B"), COSArray(listOf(this)).also { it.add(it) })
		}

		fingerprint(circle("X")) shouldBe fingerprint(circle("X"))
		fingerprint(circle("X")) shouldNotBe fingerprint(circle("Y"))
	}

	test("a layer that is switched off has another fingerprint, and so has what refers to it") {
		val layer = dictionary("Type" to COSName.OCG, "Name" to COSString("Layer"))

		listOf(layer, dictionary("Properties" to dictionary("L" to layer))).forEach {
			fingerprint(it, shown = true) shouldNotBe fingerprint(it, shown = false)
		}
		fingerprint(dictionary("Type" to name("Font")), shown = true) shouldBe
			fingerprint(dictionary("Type" to name("Font")), shown = false)
	}

	test("a page is told apart by which name stands for which resource") {
		val fonts = listOf("X", "Y").map { dictionary("Name" to name(it)) }

		/** Resources of one [kind] whose names stand for the fonts at [indices], one after the other. */
		fun resources(vararg indices: Int, kind: String = "Font") = dictionary(
			kind to dictionary(*indices.mapIndexed { index, font -> "F$index" to fonts[font] }.toTypedArray()),
		)
		val same = listOf(
			resources(0, 1, 0), dictionary("Font" to COSObject(resources(0, 1, 0).getCOSDictionary(COSName.FONT))),
			dictionary("Font" to dictionary(*(0..2).map { "F$it" to COSObject(fonts[it % 2]) }.toTypedArray())),
		)

		same.map { fingerprint(page("A", it)) }.toSet() shouldHaveSize 1
		listOf(
			page("A", resources(0, 1, 0)), page("A", resources(0, 1, 1)), page("A", resources(0, 1)),
			page("A", resources(1, 0, 0)), page("A", resources(0, 1, 0, kind = "XObject")), page("A", dictionary()),
			page("B", resources(0, 1, 0)), page("A", dictionary("Font" to dictionary(), "F0" to dictionary())),
			page("A", dictionary("Font" to dictionary("F0" to fonts[0]))),
			page("A", dictionary("Font" to dictionary("G0" to fonts[0]))),
			page("A", dictionary("Font" to dictionary())).apply { setItem(name("S"), name("T")) },
			page("A", dictionary("Font" to dictionary(), "S" to dictionary(), "T" to dictionary())),
		).map { fingerprint(it) }.shouldBeUnique()
	}

	test("a stream and a resource are read once, however many pages are drawn from them") {
		var reads = 0

		/** A stream that counts how often it is read. */
		fun counted() = object : COSStream() {
			override fun createRawInputStream(): InputStream = super.createRawInputStream().also { reads++ }
		}.apply { createRawOutputStream().use { it.write(ByteArray(20_000)) } }

		var visits = 0
		val font = object : COSDictionary() {
			override fun entrySet() = super.entrySet().also { visits++ }
		}.apply { setItem(name("Data"), counted()) }
		val contents = counted()
		val fingerprints = Fingerprints { true }

		val pages = listOf("A", "B", "C").map { extra ->
			val page = page(extra, dictionary("Font" to dictionary("F" to font)))
			fingerprints.of(page.apply { setItem(name("Contents"), COSArray(listOf(contents, name(extra)))) })
		}

		pages.shouldBeUnique()
		reads shouldBe 2
		visits shouldBe 1
	}

	test("a resource that draws from the resources of its page is read to the end") {
		/** A page with a form that has the same resources as the page itself, and holds [content]. */
		fun circle(content: String): COSDictionary {
			val forms = dictionary()
			val resources = dictionary("XObject" to forms)
			forms.setItem(name("Fm"), stream(content, "Resources" to resources))
			return page("A", resources)
		}

		fingerprint(circle("X")) shouldBe fingerprint(circle("X"))
		fingerprint(circle("X")) shouldNotBe fingerprint(circle("Y"))
	}
})
