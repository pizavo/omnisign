package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentProperties
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

/**
 * Verifies that [PageFingerprints] tells two states of a page apart by everything PDFBox draws the page from, and not
 * by what does not show, such as the author of a comment.
 */
class PageFingerprintsTest : FunSpec({

	/** The name [text] stands for in a PDF. */
	fun name(text: String): COSName = COSName.getPDFName(text)

	/** A dictionary with [entries]. */
	fun dictionary(vararg entries: Pair<String, COSBase>) = COSDictionary().apply {
		entries.forEach { (key, value) -> setItem(name(key), value) }
	}

	/** An array of [numbers]. */
	fun numbers(vararg numbers: Number) = COSArray(numbers.map { COSFloat(it.toFloat()) })

	/** A stream that holds [content]. */
	fun stream(content: String) = COSStream().apply {
		createOutputStream().use { it.write(content.encodeToByteArray()) }
	}

	/** The fingerprints of a page, which [adjust] changes, and of its annotations. */
	fun fingerprints(adjust: PDDocument.(PDPage) -> Unit): List<String> = PDDocument().use { document ->
		val page = PDPage(PDRectangle(200f, 100f)).also(document::addPage)
		page.cosObject.setItem(COSName.CONTENTS, stream("0 g"))
		page.resources = PDResources(dictionary("Font" to dictionary("F" to dictionary("Name" to name("F")))))
		document.adjust(page)
		PageFingerprints(document).of(document.getPage(0), page.annotations)
	}

	/** The fingerprints of a page and of its only annotation, which is of the kind [subtype] and has [entries]. */
	fun annotated(subtype: String, vararg entries: Pair<String, COSBase>): List<String> = fingerprints { page ->
		val annotation = dictionary("Subtype" to name(subtype), "Rect" to numbers(10, 10, 60, 30), *entries)
		page.annotations = listOf(PDAnnotation.createAnnotation(annotation))
	}

	/** The entry with a look whose stream holds [content]. */
	fun look(content: String) = "AP" to dictionary("N" to stream(content))

	/** The entry with the looks "On" and "Off", each filled with its own gray. */
	fun looks(on: String) = "AP" to dictionary("N" to dictionary("On" to stream(on), "Off" to stream("0.5 g")))

	val plain = fingerprints {}

	test("a page is told apart by its contents, its resources, its size and how it is turned") {
		fingerprints {} shouldBe plain
		mapOf<String, PDDocument.(PDPage) -> Unit>(
			"the contents" to { it.cosObject.setItem(COSName.CONTENTS, stream("1 g")) },
			"no contents" to { it.cosObject.removeItem(COSName.CONTENTS) },
			"a font" to { it.resources = PDResources(dictionary("Font" to dictionary("F" to dictionary()))) },
			"no resources" to { it.cosObject.removeItem(COSName.RESOURCES) },
			"the shown part" to { it.cropBox = PDRectangle(5f, 0f, 195f, 100f) },
			"the turn" to { it.rotation = 180 },
		).forEach { (what, change) ->
			withClue(what) { fingerprints(change) shouldNotBe plain }
		}
		fingerprints {
			it.mediaBox = PDRectangle(-10f, -10f, 300f, 300f)
			it.cropBox = PDRectangle(200f, 100f)
		} shouldBe plain
	}

	test("a page is told apart by which of its layers are shown") {
		/** The fingerprints of a page with a layer that is [shown] or not, or that has no state. */
		fun layered(shown: Boolean?) = fingerprints { page ->
			val layer = PDOptionalContentGroup("Layer")
			page.resources.put(name("L"), layer)
			if (shown != null) {
				documentCatalog.ocProperties = PDOptionalContentProperties().apply { addGroup(layer) }
				documentCatalog.ocProperties.setGroupEnabled(layer, shown)
			}
		}

		layered(true) shouldBe layered(null)
		layered(true) shouldNotBe layered(false)
	}

	test("an annotation is told apart by its look, its place and what decides whether it shows") {
		val stamp = annotated("Stamp", look("0.2 g"))
		val layer = dictionary("Type" to COSName.OCG)

		stamp shouldHaveSize 2
		annotated("Stamp", look("0.2 g"), "Contents" to COSString("words"), "T" to COSString("author")) shouldBe stamp
		mapOf(
			"the look" to annotated("Stamp", look("0.9 g")),
			"the place" to annotated("Stamp", look("0.2 g"), "Rect" to numbers(10, 11, 60, 31)),
			"not turning with the page" to annotated("Stamp", look("0.2 g"), "F" to COSInteger.get(16)),
			"not shown when unknown" to annotated("Stamp", look("0.2 g"), "F" to COSInteger.get(1)),
			"a layer" to annotated("Stamp", look("0.2 g"), "OC" to layer),
		).forEach { (what, changed) ->
			withClue(what) { changed shouldNotBe stamp }
		}
	}

	test("an annotation whose look paints nothing does not count, and one that may paint something does") {
		/** The fingerprints of a page and of an annotation whose look holds [content], packed by [filter]. */
		fun looking(content: String, filter: COSBase? = null, vararg entries: Pair<String, COSBase>) =
			annotated("Widget", "AP" to dictionary("N" to COSStream().apply {
				createOutputStream(filter).use { it.write(content.encodeToByteArray()) }
				entries.forEach { (key, value) -> setItem(name(key), value) }
			}))
		val filters = listOf(null, COSName.FLATE_DECODE)

		listOf(
			"", "q Q", "/Tx BMC EMC", "/Tx BMC \nEMC\n", "% DSBlank\n", "q\t%DSBlank\r\nQ", " ".repeat(63),
		).forEach { blank ->
			filters.forEach { withClue("$blank, $it") { looking(blank, it) shouldBe plain } }
		}
		listOf(
			"0 0 9 9 re f", "/Tx BMC (100 %) Tj EMC", "q % \n0 0 9 9 re f Q", " ".repeat(64) + "0 0 9 9 re f",
			" ".repeat(64), "% 0 0 9 9 re f", "q\r\n% 0 0 9 9 re f\r\nQ", "%\u000cq", "q\u0000Q",
		).forEach { painted ->
			filters.forEach { withClue("$painted, $it") { looking(painted, it) shouldHaveSize 2 } }
		}
		looking("q Q", COSName.LZW_DECODE) shouldHaveSize 2
		looking("q Q", null, "Filter" to COSName.FLATE_DECODE) shouldHaveSize 2
		looking("", null, "Filter" to COSName.FLATE_DECODE) shouldBe plain
		annotated("Widget", "AP" to dictionary("N" to COSStream())) shouldBe plain
	}

	/** A look that holds [packed] as it is and has [entries]. */
	fun packedLook(packed: ByteArray, vararg entries: Pair<String, COSBase>) = COSStream().apply {
		createRawOutputStream().use { it.write(packed) }
		entries.forEach { (key, value) -> setItem(name(key), value) }
	}

	/** The fingerprints of a page and of a field with [look]. */
	fun shown(look: COSStream) = annotated("Widget", "AP" to dictionary("N" to look))

	/** "q Q", which paints nothing, packed with nothing special about it. */
	val packed = ByteArrayOutputStream().also { out ->
		DeflaterOutputStream(out).use { it.write("q Q".encodeToByteArray()) }
	}.toByteArray()
	val flate = "Filter" to COSName.FLATE_DECODE

	test("a look counts that another program might unpack to something else, whatever it unpacks to here") {
		shown(packedLook(packed, flate)) shouldBe plain
		shown(packedLook(packed, "Filter" to COSArray(listOf(COSName.FLATE_DECODE)))) shouldBe plain
		shown(packedLook("q Q".encodeToByteArray(), "Filter" to COSArray())) shouldBe plain
		listOf("DecodeParms", "DP", "F", "FFilter", "FDecodeParms").forEach { entry ->
			withClue(entry) {
				shown(packedLook(packed, flate, entry to dictionary())) shouldHaveSize 2
				shown(packedLook(ByteArray(0), entry to dictionary())) shouldHaveSize 2
			}
		}
		mapOf(
			"two filters" to packedLook(packed, "Filter" to COSArray(List(2) { COSName.FLATE_DECODE })),
			"a filter that is no name" to packedLook("q Q".encodeToByteArray(), "Filter" to COSInteger.ONE),
			"something behind the data" to packedLook(packed + 0, flate),
			"much behind the data" to packedLook(packed + ByteArray(100), flate),
			"an end that is missing" to packedLook(packed.copyOf(packed.size - 1), flate),
			"a checksum that is wrong" to packedLook(packed.copyOf(packed.size - 1) + 99, flate),
		).forEach { (what, look) ->
			withClue(what) { shown(look) shouldHaveSize 2 }
		}
	}

	test("a drawing that not every program sees counts, though the same bytes seem to paint nothing") {
		val drawing = "%\n0 0 200 50 re f"
		val differences = drawing.encodeToByteArray().let { bytes ->
			bytes.mapIndexed { index, byte -> (byte - if (index == 0) 0 else bytes[index - 1].toInt()).toByte() }
		}.toByteArray()
		val predicted =
			dictionary("Predictor" to COSInteger.TWO, "Columns" to COSInteger.get(drawing.length.toLong()))
		val looks = listOf(
			COSStream().apply {
				createOutputStream(COSName.FLATE_DECODE).use { it.write(differences) }
				setItem(COSName.DECODE_PARMS, predicted)
			},
			packedLook(unpackedBySome(drawing), flate),
		)

		differences.none { it == '\n'.code.toByte() || it == '\r'.code.toByte() } shouldBe true
		looks.forEach { look ->
			look.createInputStream().use { it.readBytes().decodeToString() } shouldBe drawing
			shown(look) shouldHaveSize 2
		}
	}

	test("an annotation with several looks is told apart by the one it shows") {
		val on = annotated("Widget", looks("0.2 g"), "AS" to name("On"))

		annotated("Widget", looks("0.3 g"), "AS" to name("On")) shouldNotBe on
		annotated("Widget", looks("0.2 g"), "AS" to name("Off")) shouldNotBe on
		annotated("Widget", looks("0.2 g"), "AS" to name("Off")) shouldBe
			annotated("Widget", looks("0.3 g"), "AS" to name("Off"))
		annotated("Widget", looks("0.2 g"), "AS" to name("None")) shouldBe plain
	}

	test("an annotation that is not drawn does not count") {
		mapOf(
			"hidden" to annotated("Stamp", look("0.2 g"), "F" to COSInteger.get(2)),
			"not shown on a screen" to annotated("Stamp", look("0.2 g"), "F" to COSInteger.get(32)),
			"no width" to annotated("Widget", look("0.2 g"), "Rect" to numbers(10, 10, 10, 30)),
			"no height" to annotated("Widget", look("0.2 g"), "Rect" to numbers(10, 10, 60, 10)),
			"a form field without a look or a value" to annotated("Widget", "T" to COSString("name")),
			"a hidden form field" to annotated("Widget", "V" to COSString("value"), "F" to COSInteger.get(2)),
			"a form field without room" to
				annotated("Widget", "V" to COSString("value"), "Rect" to numbers(10, 10, 60, 10)),
		).forEach { (what, undrawn) ->
			withClue(what) { undrawn shouldBe plain }
		}
	}

	test("a form field is told apart by its value, its own or that of a field above it, and a signature is not") {
		val value = "V" to COSString("100")

		/** The fingerprints of a page and of a form field that shows the same whatever its [entries] are. */
		fun field(vararg entries: Pair<String, COSBase>) = annotated("Widget", look("0.2 g"), *entries)

		mapOf(
			"no value" to field(),
			"another value" to field("V" to COSString("900")),
			"a value with another formatting" to field(value, "RV" to COSString("900")),
			"a value listed with another text" to field(value, "Opt" to COSArray(listOf(COSString("900")))),
		).forEach { (what, changed) ->
			withClue(what) { changed shouldNotBe field(value) }
		}
		field("Parent" to dictionary("Parent" to dictionary(value))) shouldBe field(value)
		field(value, "Parent" to dictionary("V" to COSString("900"))) shouldBe field(value)
		field("Parent" to dictionary().apply { setItem(COSName.PARENT, this) }) shouldBe field()
		field("FT" to COSName.SIG, value) shouldBe field("FT" to COSName.SIG)
		field("Parent" to dictionary("FT" to COSName.SIG, value)) shouldBe field("FT" to COSName.SIG)
		field(value, "F" to COSInteger.get(16)) shouldNotBe field(value)
		annotated("Widget", look(""), value) shouldHaveSize 2
		annotated("Stamp", look("0.2 g"), value) shouldBe annotated("Stamp", look("0.2 g"))
	}

	test("an annotation without a look is told apart by what PDFBox makes one up from") {
		val ink = annotated("Ink", "InkList" to COSArray(listOf(numbers(1, 1, 9, 9))))
		val flat = "Rect" to numbers(10, 10, 10, 10)

		annotated("Ink", "InkList" to COSArray(listOf(numbers(1, 1, 9, 8)))) shouldNotBe ink
		annotated("Ink", flat, "InkList" to COSArray(listOf(numbers(1, 1, 9, 9)))) shouldNotBe
			annotated("Ink", flat, "InkList" to COSArray(listOf(numbers(1, 1, 9, 8))))
		annotated(
			"Ink", "InkList" to COSArray(listOf(numbers(1, 1, 9, 9))), "Contents" to COSString("words"),
			"T" to COSString("author"), "M" to COSString("today"), "NM" to COSString("id"), "P" to dictionary(),
			"Popup" to dictionary(), "IRT" to dictionary(), "A" to dictionary(), "Dest" to COSArray(),
		) shouldBe ink
		listOf("FreeText", "Line").forEach { kind ->
			withClue(kind) {
				annotated(kind, "Contents" to COSString("a")) shouldNotBe annotated(kind, "Contents" to COSString("b"))
			}
		}
	}

	test("a text annotation without a look is told apart by the font and the style the form of the document gives it") {
		/** The fingerprints of an annotation of the kind [subtype] in a document whose form has [entries]. */
		fun text(subtype: String, vararg entries: Pair<String, COSBase>) = fingerprints { page ->
			val annotation = dictionary("Subtype" to name(subtype), "Rect" to numbers(10, 10, 60, 30))
			documentCatalog.cosObject.setItem(COSName.ACRO_FORM, dictionary(*entries))
			page.annotations = listOf(PDAnnotation.createAnnotation(annotation))
		}
		val style = "DA" to COSString("/F 9 Tf")
		val font = "DR" to dictionary("Font" to dictionary("F" to dictionary("Name" to name("F"))))
		val others = listOf(
			arrayOf("DA" to COSString("/F 12 Tf"), font),
			arrayOf(style, "DR" to dictionary("Font" to dictionary("F" to dictionary("Name" to name("G"))))),
		)

		others.forEach { other ->
			text("FreeText", *other) shouldNotBe text("FreeText", style, font)
			text("Line", *other) shouldBe text("Line", style, font)
		}
	}

	test("an annotation that does not turn with the page is told apart by what a new look would be made up from too") {
		/** The fingerprints of ink that stays upright and has a look, in [color]. */
		fun ink(color: Number, flags: Long) =
			annotated("Ink", look("0.2 g"), "C" to numbers(color), "F" to COSInteger.get(flags))

		ink(0.1, flags = 16) shouldNotBe ink(0.2, flags = 16)
		ink(0.1, flags = 4) shouldBe ink(0.2, flags = 4)
	}
})
