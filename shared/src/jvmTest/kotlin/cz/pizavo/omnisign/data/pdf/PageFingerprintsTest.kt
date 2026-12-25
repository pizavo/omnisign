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
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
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
 * Verifies that [PageFingerprints] tells two states of a page apart by everything a program can draw the page from and
 * by all that its annotations and form fields hold, and not by what a program changes that only signs the document.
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

	/** The fingerprints of a page, which [adjust] changes, and of its annotations. The tree names it through [above]. */
	fun fingerprints(
		vararg above: COSDictionary,
		adjust: PDDocument.(PDPage) -> Unit,
	): List<String> = PDDocument().use { document ->
		val page = PDPage(PDRectangle(200f, 100f)).also(document::addPage)
		page.cosObject.setItem(COSName.CONTENTS, stream("0 g"))
		page.resources = PDResources(dictionary("Font" to dictionary("F" to dictionary("Name" to name("F")))))
		document.adjust(page)
		PageFingerprints(document).of(document.getPage(0), page.annotations, above.toList())
	}

	/** The fingerprints of a page and of its only annotation, which is of the kind [subtype] and has [entries]. */
	fun annotated(subtype: String, vararg entries: Pair<String, COSBase>): List<String> = fingerprints { page ->
		val annotation = dictionary("Subtype" to name(subtype), "Rect" to numbers(10, 10, 60, 30), *entries)
		page.annotations = listOf(PDAnnotation.createAnnotation(annotation))
	}

	/** An array of what each of [texts] is as a number in a PDF. */
	fun written(vararg texts: String) = COSArray(texts.map { COSNumber.get(it) })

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
			withClue(what) { fingerprints(adjust = change) shouldNotBe plain }
		}
		listOf(
			"Group" to dictionary("K" to COSBoolean.TRUE), "UserUnit" to COSInteger.TWO, "AA" to dictionary(),
			"AF" to COSArray(listOf(dictionary())),
		).forEach { (key, value) ->
			withClue(key) { fingerprints { it.cosObject.setItem(name(key), value) } shouldNotBe plain }
		}
	}

	test("a page is told apart by all it can take from the parts of the page tree above it, whatever their type") {
		val pages = "Type" to COSName.PAGES
		val box = "XObject" to dictionary("Names" to stream("0.5 g"))
		val taken = listOf(
			"MediaBox" to numbers(0, 0, 90, 90), "CropBox" to numbers(5, 5, 90, 90), "Rotate" to COSInteger.get(90),
			"Resources" to dictionary(box),
		)

		/** The fingerprints of a page that has nothing of its own below [above], which it names itself or not. */
		fun below(vararg above: COSDictionary, isNamed: Boolean) =
			fingerprints(*if (isNamed) emptyArray() else above) { page ->
				taken.forEach { (key, _) -> page.cosObject.removeItem(name(key)) }
				page.cosObject.removeItem(COSName.PARENT)
				if (isNamed) page.cosObject.setItem(COSName.PARENT, above.first())
			}

		taken.forEach { (key, value) ->
			listOf(true, false).forEach { isNamed ->
				withClue("$key, named by the page: $isNamed") {
					listOf(arrayOf(pages), emptyArray()).forEach { type ->
						below(dictionary(*type, key to value), isNamed = isNamed) shouldNotBe
							below(dictionary(*type), isNamed = isNamed)
					}
				}
			}
		}
		val top = dictionary("Resources" to dictionary(box))
		below(dictionary("Parent" to top), isNamed = true) shouldNotBe
			below(dictionary("Parent" to dictionary()), isNamed = true)
		below(dictionary("Parent" to top, "Resources" to dictionary()), isNamed = true) shouldNotBe
			below(dictionary("Parent" to dictionary(), "Resources" to dictionary()), isNamed = true)
		below(dictionary(), top, isNamed = false) shouldNotBe below(dictionary(), dictionary(), isNamed = false)
		below(dictionary("Parent" to top.apply { setItem(COSName.PARENT, this) }), isNamed = true) shouldBe
			below(dictionary("Parent" to dictionary("Resources" to dictionary(box))), isNamed = true)
	}

	test("a page that has for itself now what it took from above it, or what every program takes, is the same") {
		val above = dictionary(
			"Type" to COSName.PAGES, "Resources" to dictionary("Font" to dictionary("F" to dictionary())),
			"MediaBox" to numbers(0, 0, 90, 90),
		)

		/** The fingerprints of a page below [above] that has [entries] for itself. */
		fun page(vararg entries: Pair<String, COSBase>) = fingerprints(above) { page ->
			page.cosObject.run {
				listOf(COSName.MEDIA_BOX, COSName.RESOURCES).forEach(::removeItem)
				setItem(COSName.PARENT, above)
				addAll(dictionary(*entries))
			}
		}

		page(
			"Resources" to dictionary("Font" to dictionary("F" to dictionary())),
			"MediaBox" to COSArray(listOf(COSInteger.ZERO, COSInteger.ZERO, COSInteger.get(90), COSFloat("90.0"))),
			"CropBox" to numbers(0, 0, 90, 90), "Rotate" to COSInteger.ZERO,
		) shouldBe page()
		page("CropBox" to numbers(0, 0, 90, 80)) shouldNotBe page()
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

	test("an annotation is told apart by its look, its place and everything it holds") {
		/** The fingerprints of a page and of a stamp with [entries]. */
		fun stamp(vararg entries: Pair<String, COSBase>) = annotated("Stamp", look("0.2 g"), *entries)

		stamp() shouldHaveSize 2
		mapOf(
			"the look" to annotated("Stamp", look("0.9 g")),
			"the place" to stamp("Rect" to numbers(10, 11, 60, 31)),
			"not turning with the page" to stamp("F" to COSInteger.get(16)),
			"not shown when unknown" to stamp("F" to COSInteger.get(1)),
			"hidden" to stamp("F" to COSInteger.get(2)),
			"printed" to stamp("F" to COSInteger.get(4)),
			"not shown on a screen" to stamp("F" to COSInteger.get(32)),
			"a layer" to stamp("OC" to dictionary("Type" to COSName.OCG)),
			"the words of a comment" to stamp("Contents" to COSString("words")),
			"their formatting" to stamp("RC" to COSString("words")),
			"the author" to stamp("T" to COSString("author")),
			"what a click does" to stamp("A" to dictionary("URI" to COSString("https://example.com"))),
			"something unknown" to stamp("X" to COSInteger.ONE),
		).also { it.values.shouldBeUnique() }.forEach { (what, changed) ->
			withClue(what) { changed shouldNotBe stamp() }
		}
	}

	test("an annotation is told apart by its look wherever a program may find room for it") {
		listOf(
			arrayOf("50", "400", "150", "420", "0"), arrayOf("5e1", "400", "150", "420"), arrayOf("50", "400", "150"),
			arrayOf("50", "400", "5e1", "400"),
		).forEach { place ->
			withClue(place.toList()) {
				val rectangle = "Rect" to written(*place)

				annotated("Widget", look("0.2 g"), rectangle) shouldNotBe annotated("Widget", look("0.9 g"), rectangle)
			}
		}
		annotated("Widget", look("0.2 g"), "Rect" to COSNull.NULL) shouldNotBe
			annotated("Widget", look("0.9 g"), "Rect" to COSNull.NULL)
	}

	test("the place of an annotation counts by its corners, and by how it is written where programs may differ") {
		/** The fingerprints of a page and of a field in [place]. */
		fun at(vararg place: String) = annotated("Widget", "Rect" to written(*place))
		val field = at("50", "400", "150", "420")

		at("50.0", "+400", "150.", "420.00") shouldBe field
		at("150", "420", "50", "400") shouldBe field
		listOf(
			at("5e1", "400", "150", "420"), at("50", "400", "150", "420", "0"), at("50", "400", "150"),
			annotated("Widget", "Rect" to COSNull.NULL),
		).also { it.shouldBeUnique() }.forEach { it shouldNotBe field }
	}

	test("flags that are not written as a whole number count as they are") {
		listOf("F", "Ff").forEach { key ->
			withClue(key) {
				listOf(
					annotated("Widget"), annotated("Widget", key to COSInteger.TWO),
					annotated("Widget", key to COSFloat("2.0")), annotated("Widget", key to COSFloat("4.0")),
				).shouldBeUnique()
				annotated("Widget", key to COSInteger.get((1L shl 32) + 2)) shouldNotBe
					annotated("Widget", key to COSInteger.TWO)
				annotated("Widget", key to COSInteger.ZERO) shouldBe annotated("Widget")
			}
		}
	}

	test("what a program changes that only signs the document does not count, and neither does what leads elsewhere") {
		val lock = 64 + 128 + 512L

		listOf(COSName.getPDFName("Stamp") to 4L, COSName.WIDGET to 0L).forEach { (subtype, flags) ->
			/** The fingerprints of a page and of an annotation that shows no matter what [entries] it has. */
			fun shown(vararg entries: Pair<String, COSBase>) =
				annotated(subtype.name, look("0.2 g"), "F" to COSInteger.get(flags), *entries)

			mapOf(
				"when it was changed" to shown("M" to COSString("today")),
				"its identifier" to shown("NM" to COSString("id")),
				"its number in the structure" to shown("StructParent" to COSInteger.ONE),
				"whether its window is open" to shown("Open" to COSBoolean.TRUE),
				"that nobody may change it" to shown("F" to COSInteger.get(flags + lock)),
				"its page" to shown("P" to dictionary("X" to COSInteger.ONE)),
				"its window" to shown("Popup" to dictionary("X" to COSInteger.ONE)),
				"its parts" to shown("Kids" to COSArray(listOf(dictionary()))),
			).forEach { (what, changed) ->
				withClue("${subtype.name}: $what") { changed shouldBe shown() }
			}
			shown("F" to COSInteger.get(flags + 1024)) shouldNotBe shown()
		}
	}

	test("a page, a field or an annotation that an annotation names counts by its number and not by what is in it") {
		/** The fingerprints of an annotation that leads through [entries] to the object 7, which holds [content]. */
		fun leading(entries: (COSBase) -> Pair<String, COSBase>, content: String, number: Long = 7) =
			annotated("Popup", entries(COSObject(dictionary("X" to COSString(content)), COSObjectKey(number, 0))))

		mapOf<String, (COSBase) -> Pair<String, COSBase>>(
			"a place" to { "Dest" to COSArray(listOf(it, name("Fit"))) },
			"an action" to { "A" to dictionary("S" to name("GoTo"), "D" to COSArray(listOf(it, name("Fit")))) },
			"fields to send" to { "A" to dictionary("Fields" to COSArray(listOf(it))) },
			"the comment it answers" to { "IRT" to it },
		).forEach { (what, entries) ->
			withClue(what) {
				leading(entries, "a") shouldBe leading(entries, "b")
				leading(entries, "a") shouldNotBe leading(entries, "a", number = 8)
			}
		}
		leading({ "A" to it }, "a") shouldNotBe leading({ "A" to it }, "b")
	}

	test("the window of a comment is told apart by the words of the comment, which need not be on a page") {
		/** The fingerprints of the window of a comment with the number 7, which has [entries] itself. */
		fun window(vararg entries: Pair<String, COSBase>, number: Long = 7) =
			annotated("Popup", "Parent" to COSObject(dictionary(*entries), COSObjectKey(number, 0)))
		val text = "Contents" to COSString("agreed")

		window(text) shouldBe window(text, "M" to COSString("D:2026"))
		window(text) shouldNotBe window("Contents" to COSString("refused"))
		window(text) shouldNotBe window(text, number = 8)
	}

	test("a page is told apart by the annotations of the parts of the page tree above it") {
		/** The fingerprints of a page below a part of the tree with an annotation of this [gray], if there is one. */
		fun below(gray: String?, isNamed: Boolean): List<String> {
			val stamp = dictionary("Subtype" to name("Stamp"), "Rect" to numbers(10, 10, 60, 30), look("$gray g"))
			val part = if (gray == null) dictionary() else dictionary("Annots" to COSArray(listOf(stamp)))
			return if (isNamed) fingerprints(part) {} else
				fingerprints { page -> page.cosObject.getCOSDictionary(COSName.PARENT).addAll(part) }
		}

		listOf(true, false).forEach { isNamed ->
			withClue(isNamed) {
				below("0.2", isNamed) shouldBe below("0.2", isNamed)
				below("0.2", isNamed) shouldNotBe below("0.9", isNamed)
				below("0.2", isNamed) shouldNotBe below(gray = null, isNamed)
			}
		}
	}

	test("a link that names a place is told apart by where the document has that place") {
		/** The object with [number] of a page. */
		fun page(number: Long) = COSObject(dictionary("X" to COSString("$number")), COSObjectKey(number, 0))

		/** The fingerprints of a link with [entries] in a document whose catalog has [names]. */
		fun link(names: Pair<String, COSBase>, vararg entries: Pair<String, COSBase>) = fingerprints { page ->
			documentCatalog.cosObject.addAll(dictionary(names))
			val link = dictionary("Subtype" to name("Link"), "Rect" to numbers(10, 10, 60, 30), *entries)
			page.annotations = listOf(PDAnnotation.createAnnotation(link))
		}

		/** The tree of names with "terms", which leads to the page with [number], through a dictionary or not. */
		fun tree(number: Long, isWrapped: Boolean): Pair<String, COSBase> {
			val place = COSArray(listOf(page(number), name("Fit")))
			val leaf = dictionary(
				"Names" to COSArray(listOf(COSString("terms"), if (isWrapped) dictionary("D" to place) else place)),
			)
			return "Names" to dictionary("Dests" to dictionary("Kids" to COSArray(listOf(leaf))))
		}

		listOf(
			"Dest" to COSString("terms"), "A" to dictionary("S" to name("GoTo"), "D" to COSString("terms")),
		).forEach { entry ->
			listOf(true, false).forEach { isWrapped ->
				withClue("$entry, $isWrapped") {
					link(tree(7, isWrapped), entry) shouldBe link(tree(7, isWrapped), entry)
					link(tree(7, isWrapped), entry) shouldNotBe link(tree(8, isWrapped), entry)
				}
			}
		}
		val old = "Dest" to name("terms")
		link("Dests" to dictionary("terms" to COSArray(listOf(page(7)))), old) shouldNotBe
			link("Dests" to dictionary("terms" to COSArray(listOf(page(8)))), old)
		link(tree(7, false), "Dest" to COSString("other")) shouldBe link(tree(8, false), "Dest" to COSString("other"))
		listOf("Contents", "T").forEach { key ->
			link(tree(7, false), key to COSString("terms")) shouldBe link(tree(8, false), key to COSString("terms"))
		}
	}

	test("a picture that an annotation names counts with everything in it, whatever the names of its parts") {
		/** The fingerprints of an annotation with an icon, which has the object 7 as its [key], with [content]. */
		fun icon(key: String, content: String): List<String> {
			val font = COSObject(dictionary("X" to COSString(content)), COSObjectKey(7, 0))
			val icon = stream("0.2 g").apply { setItem(name(key), font) }
			return annotated("Widget", "MK" to dictionary("I" to icon))
		}

		listOf("D", "P", "Kids", "X").forEach { key ->
			withClue(key) { icon(key, "a") shouldNotBe icon(key, "b") }
		}
	}

	test("a look that paints nothing counts like none, and one that may paint something does not") {
		val blankField = annotated("Widget")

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
			filters.forEach { withClue("$blank, $it") { looking(blank, it) shouldBe blankField } }
		}
		listOf(
			"0 0 9 9 re f", "/Tx BMC (100 %) Tj EMC", "q % \n0 0 9 9 re f Q", " ".repeat(64) + "0 0 9 9 re f",
			" ".repeat(64), "% 0 0 9 9 re f", "q\r\n% 0 0 9 9 re f\r\nQ", "%\u000cq", "q\u0000Q",
		).forEach { painted ->
			filters.forEach { withClue("$painted, $it") { looking(painted, it) shouldNotBe blankField } }
		}
		looking("q Q", COSName.LZW_DECODE) shouldNotBe blankField
		looking("q Q", null, "Filter" to COSName.FLATE_DECODE) shouldNotBe blankField
		looking("", null, "Filter" to COSName.FLATE_DECODE) shouldBe blankField
		annotated("Widget", "AP" to dictionary("N" to COSStream())) shouldBe blankField
		annotated("Highlight", look("")) shouldNotBe annotated("Highlight")
	}

	/** A look that holds [packed] as it is and has [entries]. */
	fun packedLook(packed: ByteArray, vararg entries: Pair<String, COSBase>) = COSStream().apply {
		createRawOutputStream().use { it.write(packed) }
		entries.forEach { (key, value) -> setItem(name(key), value) }
	}

	/** The fingerprints of a page and of a field with [look]. */
	fun shown(look: COSStream) = annotated("Widget", "AP" to dictionary("N" to look))
	val blankField = annotated("Widget")

	/** "q Q", which paints nothing, packed with nothing special about it. */
	val packed = ByteArrayOutputStream().also { out ->
		DeflaterOutputStream(out).use { it.write("q Q".encodeToByteArray()) }
	}.toByteArray()
	val flate = "Filter" to COSName.FLATE_DECODE

	test("a look counts that another program might unpack to something else, whatever it unpacks to here") {
		shown(packedLook(packed, flate)) shouldBe blankField
		shown(packedLook(packed, "Filter" to COSArray(listOf(COSName.FLATE_DECODE)))) shouldBe blankField
		shown(packedLook("q Q".encodeToByteArray(), "Filter" to COSArray())) shouldBe blankField
		listOf("DecodeParms", "DP", "F", "FFilter", "FDecodeParms").forEach { entry ->
			withClue(entry) {
				shown(packedLook(packed, flate, entry to dictionary())) shouldNotBe blankField
				shown(packedLook(ByteArray(0), entry to dictionary())) shouldNotBe blankField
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
			withClue(what) { shown(look) shouldNotBe blankField }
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
			shown(look) shouldNotBe blankField
		}
	}

	test("an annotation with several looks is told apart by each of them, also by those it shows only at times") {
		/** The fingerprints of a page and of a stamp that has [others] besides its usual look. */
		fun stamp(vararg others: Pair<String, COSBase>) =
			annotated("Stamp", "AP" to dictionary("N" to stream("0.2 g"), *others))

		listOf("On", "Off", "None").forEach { state ->
			withClue(state) {
				annotated("Widget", looks("0.2 g"), "AS" to name(state)) shouldNotBe
					annotated("Widget", looks("0.3 g"), "AS" to name(state))
			}
		}
		annotated("Widget", looks("0.2 g"), "AS" to name("On")) shouldNotBe
			annotated("Widget", looks("0.2 g"), "AS" to name("Off"))
		listOf(
			stamp(),
			stamp("R" to stream("0.3 g")),
			stamp("R" to stream("0.4 g")),
			stamp("D" to stream("0.3 g")),
			stamp("R" to stream("0.3 g"), "D" to stream("0.4 g")),
			stamp("R" to stream("0.4 g"), "D" to stream("0.3 g")),
			stamp("R" to dictionary("On" to stream("0.3 g"))),
			stamp("R" to dictionary("Off" to stream("0.3 g"))),
			stamp("R" to stream("")),
		).shouldBeUnique()
		stamp("R" to stream("0.3 g")) shouldBe stamp("R" to stream("0.3 g"))
	}

	test("a look shown only at times counts for nothing where it is blank and hides nothing, and without room") {
		val blank = stream("q Q")
		val off = "AS" to name("Off")
		val flat = "Rect" to numbers(10, 10, 60, 10)

		listOf(
			dictionary("N" to blank, "R" to blank, "D" to dictionary("On" to blank, "Off" to blank)),
			dictionary("N" to dictionary("On" to blank, "Off" to blank)),
			dictionary("R" to blank),
		).forEach { looks ->
			withClue(looks) { annotated("Widget", "AP" to looks, off) shouldBe annotated("Widget", off) }
		}
		annotated("Widget", "AP" to dictionary("N" to blank, "R" to stream("0.2 g"))) shouldNotBe annotated("Widget")
		annotated("Widget", "AP" to dictionary("R" to stream("0.2 g")), flat) shouldBe annotated("Widget", flat)
	}

	test("an annotation without room is told apart by what it holds and not by its look, which is not drawn") {
		listOf(numbers(10, 10, 10, 30), numbers(10, 10, 60, 10)).forEach { flat ->
			/** The fingerprints of a page and of a field that is as [flat] as a line and holds [value], in [gray]. */
			fun field(gray: String, value: String) =
				annotated("Widget", look("$gray g"), "V" to COSString(value), "Rect" to flat)

			field("0.2", "100") shouldBe field("0.9", "100")
			field("0.2", "100") shouldNotBe field("0.2", "900")
		}
	}

	test("a form field is told apart by all that it and the fields above it hold, and not by its signature") {
		val value = "V" to COSString("100")

		/** The fingerprints of a page and of a form field that shows the same whatever its [entries] are. */
		fun field(vararg entries: Pair<String, COSBase>) = annotated("Widget", look("0.2 g"), *entries)

		listOf<(Array<Pair<String, COSBase>>) -> List<String>>(
			{ field(*it) }, { field("Parent" to dictionary(*it)) },
			{ field("Parent" to dictionary("Parent" to dictionary(*it))) },
		).forEachIndexed { above, held ->
			mapOf(
				"no value" to held(emptyArray()),
				"another value" to held(arrayOf("V" to COSString("900"))),
				"a value with another formatting" to held(arrayOf(value, "RV" to COSString("900"))),
				"a value listed with another text" to
					held(arrayOf(value, "Opt" to COSArray(listOf(COSString("900"))))),
				"white text" to held(arrayOf(value, "DA" to COSString("/Helv 1 Tf 1 g"))),
				"a limit of its length" to held(arrayOf(value, "MaxLen" to COSInteger.ONE)),
				"a password" to held(arrayOf(value, "Ff" to COSInteger.get(1 shl 13))),
				"a font of its own" to held(arrayOf(value, "DR" to dictionary("Font" to dictionary()))),
			).also { it.values.shouldBeUnique() }.forEach { (what, changed) ->
				withClue("$what, $above above") { changed shouldNotBe held(arrayOf(value)) }
			}
			held(arrayOf(value, "Ff" to COSInteger.ONE)) shouldBe held(arrayOf(value))
			held(arrayOf(value, "Kids" to COSArray(listOf(dictionary())))) shouldBe held(arrayOf(value))
		}
		field("Parent" to dictionary().apply { setItem(COSName.PARENT, this) }) shouldBe
			field("Parent" to dictionary())
		annotated("Stamp", "Parent" to dictionary(value)) shouldNotBe
			annotated("Stamp", "Parent" to dictionary("V" to COSString("900")))

		val signature = "V" to dictionary("Contents" to COSString("signature"))
		field("FT" to COSName.SIG, signature) shouldBe field("FT" to COSName.SIG)
		field("Parent" to dictionary("FT" to COSName.SIG, signature)) shouldBe
			field("Parent" to dictionary("FT" to COSName.SIG))
		field("V" to packedLook("100".encodeToByteArray())) shouldNotBe
			field("V" to packedLook("900".encodeToByteArray()))
	}

	test("an annotation is told apart by the fields that list it, though it does not say that they are above it") {
		/**
		 * The fingerprints of an annotation that a field with [entries] lists, through [between] others, in a form
		 * whose font "G" is [font].
		 */
		fun listed(
			vararg entries: Pair<String, COSBase>,
			between: Int = 0,
			isNamed: Boolean = false,
			font: String = "Courier",
		) =
			fingerprints { page ->
				val annotation = dictionary("Subtype" to COSName.WIDGET, "Rect" to numbers(10, 10, 60, 30))
				val field = (0 until between).fold(annotation) { part, _ -> dictionary("Kids" to COSArray(listOf(part))) }
					.let { dictionary("Kids" to COSArray(listOf(it)), *entries) }
				if (isNamed) annotation.setItem(COSName.PARENT, field)
				documentCatalog.cosObject.setItem(
					COSName.ACRO_FORM,
					dictionary(
						"Fields" to COSArray(listOf(field)),
						"DR" to dictionary("Font" to dictionary("F" to dictionary(), "G" to dictionary("X" to name(font)))),
					),
				)
				page.annotations = listOf(PDAnnotation.createAnnotation(annotation))
			}
		val value = "V" to COSString("100")

		listOf(0, 1, 5).forEach { between ->
			withClue(between) {
				listOf(
					listed(value, between = between), listed("V" to COSString("900"), between = between),
					listed(value, "Ff" to COSInteger.get(4096), between = between),
					listed(value, "DA" to COSString("/F 9 Tf"), between = between),
					listed(value, "DA" to COSString("/G 9 Tf"), between = between),
				).shouldBeUnique()
				listed(value, "Ff" to COSInteger.ONE, between = between) shouldBe listed(value, between = between)
			}
		}
		listed("DA" to COSString("/G 9 Tf")) shouldNotBe listed("DA" to COSString("/G 9 Tf"), font = "Mine")
		listed("DA" to COSString("/F 9 Tf")) shouldBe listed("DA" to COSString("/F 9 Tf"), font = "Mine")
		listed(value, isNamed = true) shouldNotBe listed("V" to COSString("900"), isNamed = true)
		listed("FT" to COSName.SIG, "V" to dictionary("Contents" to COSString("signature"))) shouldBe
			listed("FT" to COSName.SIG)
	}

	test("a field that is locked for itself keeps the other flags it has from the field above it") {
		/** The fingerprints of a page and of a field with [own] flags below one with the flag for several lines. */
		fun below(own: Long?) = annotated(
			"Widget", "Parent" to dictionary("Ff" to COSInteger.get(4096)),
			*listOfNotNull(own?.let { "Ff" to COSInteger.get(it) }).toTypedArray(),
		)

		below(4096 + 1) shouldBe below(null)
		below(1) shouldNotBe below(null)
	}

	test("an annotation without a look is told apart by what PDFBox makes one up from") {
		val ink = annotated("Ink", "InkList" to COSArray(listOf(numbers(1, 1, 9, 9))))
		val flat = "Rect" to numbers(10, 10, 10, 10)

		annotated("Ink", "InkList" to COSArray(listOf(numbers(1, 1, 9, 8)))) shouldNotBe ink
		annotated("Ink", flat, "InkList" to COSArray(listOf(numbers(1, 1, 9, 9)))) shouldNotBe
			annotated("Ink", flat, "InkList" to COSArray(listOf(numbers(1, 1, 9, 8))))
	}

	test("a text is told apart by the font and the style the form of the document gives it") {
		/** The fingerprints of an annotation of the kind [subtype] in a document whose form has [entries]. */
		fun text(subtype: String, vararg entries: Pair<String, COSBase>) = fingerprints { page ->
			val annotation = dictionary("Subtype" to name(subtype), "Rect" to numbers(10, 10, 60, 30))
			if (subtype == "Signature") annotation.addAll(dictionary("Subtype" to COSName.WIDGET, "FT" to COSName.SIG))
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
			listOf("FreeText", "Widget").forEach { text(it, *other) shouldNotBe text(it, style, font) }
			listOf("Line", "Signature").forEach { text(it, *other) shouldBe text(it, style, font) }
		}
	}
})
