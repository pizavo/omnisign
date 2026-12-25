package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESUtils
import eu.europa.esig.dss.pdf.modifications.DefaultPdfDifferencesFinder
import eu.europa.esig.dss.pdf.modifications.PdfDifferencesFinder
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.PDStream
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentProperties
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Verifies that [PageComparison] finds what DSS's own comparison finds, which draws the pages, except where a page was
 * written anew and looks the same, or a form field has another value and does not show it: that counts as a change,
 * too. It also reads documents of more than ten pages, and takes a page it cannot read for one that changed.
 */
class PageComparisonTest : FunSpec({

	/** An annotation at [y] points from the bottom of the page whose look is filled with [gray]. */
	fun PDDocument.stamp(y: Float, gray: String): PDAnnotation = PDAnnotationRubberStamp().apply {
		rectangle = PDRectangle(20f, y, 40f, 20f)
		appearance = PDAppearanceDictionary().also { looks ->
			looks.setNormalAppearance(PDAppearanceStream(this@stamp).apply {
				bBox = PDRectangle(40f, 20f)
				contentStream.createOutputStream().use { it.write("$gray g 0 0 40 20 re f".encodeToByteArray()) }
			})
		}
	}

	/** An annotation at [y] points from the bottom of the page that shows [text] in [font]. */
	fun PDDocument.label(text: String, y: Float = 10f, font: FontName = FontName.HELVETICA): PDAnnotation =
		stamp(y, "1").also { stamp ->
			val look = stamp.normalAppearanceStream
			look.resources = PDResources().apply { put(COSName.getPDFName("F"), PDType1Font(font)) }
			look.contentStream.createOutputStream().use { it.write("0 g BT /F $text ET".encodeToByteArray()) }
		}

	/** A page of 200 by 100 points that draws [content] and has the annotations [stamps] gives. */
	fun PDDocument.page(content: String, stamps: PDDocument.() -> List<PDAnnotation> = { emptyList() }): PDPage =
		PDPage(PDRectangle(200f, 100f)).also { page ->
			page.setContents(PDStream(this).apply {
				createOutputStream().use { it.write(content.encodeToByteArray()) }
			})
			page.annotations = stamps()
			addPage(page)
		}

	/** The bytes of a document that [build] makes. */
	fun pdf(build: PDDocument.() -> Unit): ByteArray = PDDocument().use { document ->
		document.build()
		ByteArrayOutputStream().also { document.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
	}

	/** The numbers of the pages this finder tells apart in [signed] and [final]. */
	fun PdfDifferencesFinder.differences(signed: ByteArray, final: ByteArray): List<Int> =
		PdfBoxDocumentReader(InMemoryDocument(signed)).use { before ->
			PdfBoxDocumentReader(InMemoryDocument(final)).use { now ->
				getVisualDifferences(before, now).map { it.page }
			}
		}

	/**
	 * Expect the comparison to find that the only page of [signed] looks different in [final] if [changed], and DSS's
	 * own one if [seen], which means that somebody can see it.
	 */
	fun expect(what: String, signed: ByteArray, final: ByteArray, changed: Boolean, seen: Boolean = changed) {
		withClue(what) {
			PageComparison().differences(signed, final) shouldBe if (changed) listOf(1) else emptyList()
			DefaultPdfDifferencesFinder().differences(signed, final) shouldBe if (seen) listOf(1) else emptyList()
		}
	}

	val square = "0.5 g 150 60 30 20 re f"

	/** A document of one page with the annotations [stamps] gives. */
	fun document(stamps: PDDocument.() -> List<PDAnnotation>) = pdf { page(square, stamps) }
	val plain = document { listOf(stamp(10f, "0.2")) }

	test("a page is told apart when DSS tells it apart, and when it was written anew") {
		val written = pdf { page("$square q Q") { listOf(stamp(10f, "0.2")) } }

		expect("nothing", plain, plain, changed = false)
		expect("saved again", plain, document { listOf(stamp(10f, "0.2")) }, changed = false)
		expect("the look of an annotation", plain, document { listOf(stamp(10f, "0.9")) }, changed = true)
		expect("the place of an annotation", plain, document { listOf(stamp(50f, "0.2")) }, changed = true)
		expect("an annotation is gone", plain, document { emptyList() }, changed = true)
		expect("one was added", plain, document { listOf(stamp(10f, "0.2"), stamp(60f, "0.9")) }, changed = false)
		expect("one was added first", plain, document { listOf(stamp(60f, "0.9"), stamp(10f, "0.2")) }, changed = false)
		expect("the contents", plain, pdf { page("0.7 g 1 1 2 2 re f") { listOf(stamp(10f, "0.2")) } }, changed = true)
		expect("the contents are written otherwise", plain, written, changed = true, seen = false)
	}

	test("a page is told apart by its size and its turn, and is found at its place") {
		/** The document [plain] with its page changed by [change]. */
		fun changed(change: PDPage.() -> Unit) = pdf { page(square) { listOf(stamp(10f, "0.2")) }.change() }
		val cropped = changed { rotation = 90; cropBox = PDRectangle(10f, 5f, 180f, 90f) }

		expect("the size", plain, changed { mediaBox = PDRectangle(201f, 100f) }, changed = true)
		expect("the part that is shown", plain, changed { cropBox = PDRectangle(0f, 0f, 199f, 100f) }, changed = true)
		expect("the turn", plain, changed { rotation = 180 }, changed = true)
		expect("a turned and cropped page", cropped, cropped, changed = false)
		PageComparison().differences(plain, pdf { page(square); page(square) }) shouldContainExactly listOf(1)
		PageComparison().differences(pdf { page("q Q"); page(square) }, plain) shouldContainExactly listOf(1)
	}

	test("a page is missing in one state when it is not there, or when only the other one's number covers it") {
		/** A document of [pages] pages that says it has [count]. */
		fun numbered(pages: Int, count: Int) = pdf {
			repeat(pages) { page(square) }
			this.pages.cosObject.setInt(COSName.COUNT, count)
		}

		/** What the comparison finds missing between two documents, each with its pages and the number it gives. */
		fun missing(signed: Pair<Int, Int>, final: Pair<Int, Int>): List<Int> {
			val (before, now) = listOf(signed, final).map { (pages, count) ->
				PageListReader(
					InMemoryDocument(numbered(pages, count)), null, PAdESUtils.DEFAULT_PDF_MEMORY_USAGE_SETTING,
				)
			}
			return before.use { now.use { PageComparison().getPagesDifferences(before, now).map { it.page } } }
		}

		missing(3 to 3, 3 to 3).shouldBeEmpty()
		missing(2 to 2, 4 to 4) shouldContainExactly listOf(3, 4)
		missing(3 to 3, 2 to 2) shouldContainExactly listOf(3)
		listOf(-1, 0, 1, 2, 9, Int.MAX_VALUE).forEach { count ->
			withClue(count) {
				missing(3 to count, 3 to count).shouldBeEmpty()
				missing(2 to count, 3 to count) shouldContainExactly listOf(3)
			}
		}
		missing(3 to 1, 3 to 3) shouldContainExactly listOf(2, 3)
		missing(3 to 3, 3 to 2) shouldContainExactly listOf(3)
		missing(3 to 3, 3 to 0) shouldContainExactly listOf(1, 2, 3)
		missing(3 to 3, 3 to 9).shouldBeEmpty()
		missing(3 to 1, 4 to 2) shouldContainExactly listOf(2, 4)
	}

	test("a page is told apart in whatever way only some programs see it") {
		/** What is missing between two documents with [objects], whose pages [signed] and [final] name. */
		fun missing(signed: String, final: String, vararg objects: Pair<Int, String>): List<Int> {
			val (before, now) = listOf(signed, final).map { tree ->
				PageListReader(
					InMemoryDocument(HandwrittenPdf(2 to "<</Type/Pages$tree>>", *objects).plain()), null,
					PAdESUtils.DEFAULT_PDF_MEMORY_USAGE_SETTING,
				)
			}
			return before.use { now.use { PageComparison().getPagesDifferences(before, now).map { it.page } } }
		}
		val plain = "<</Type/Page/MediaBox[0 0 9 9]>>"

		listOf("/Type/Page/Kids[]", "/Type/Page/Kids null", "/Kids[]", "/Type/X/Kids[]", "/Type/Pages").forEach { odd ->
			val objects = arrayOf(3 to plain, 4 to plain, 5 to "<<$odd/MediaBox[0 0 9 9]>>")
			withClue(odd) {
				missing("/Kids[3 0 R 4 0 R]/Count 2", "/Kids[3 0 R 4 0 R 5 0 R]/Count 3", *objects) shouldBe listOf(3)
				missing("/Kids[3 0 R 4 0 R]/Count 2", "/Kids[3 0 R 5 0 R]/Count 2", *objects) shouldBe listOf(2)
				missing("/Kids[3 0 R 5 0 R]/Count 2", "/Kids[3 0 R 5 0 R]/Count 2", *objects).shouldBeEmpty()
			}
		}
		listOf(1, 2).map { "<</Type/Pages/Kids[3 0 R 4 0 R]/Count $it>>" }.let { (one, two) ->
			val objects = arrayOf(3 to plain, 4 to plain, 5 to one, 6 to two)
			missing("/Kids[6 0 R 4 0 R]/Count 3", "/Kids[5 0 R 4 0 R]/Count 3", *objects) shouldBe listOf(2, 3)
			missing("/Kids[6 0 R 4 0 R]/Count 3", "/Kids[6 0 R 4 0 R]/Count 9", *objects).shouldBeEmpty()
		}
	}

	test("two annotations in the same place are told apart by the one that lies on top") {
		/** A document with an annotation in each of [grays], one on top of the other. */
		fun stacked(vararg grays: String) = document { grays.map { stamp(10f, it) } }

		expect("nothing", stacked("0.2", "0.9"), stacked("0.2", "0.9"), changed = false)
		expect("the order", stacked("0.2", "0.9"), stacked("0.9", "0.2"), changed = true)
	}

	test("a text is told apart when DSS tells it apart, and when it cannot be seen") {
		/** A document of one page whose annotation shows [text] in [font], at [y] points from the bottom. */
		fun labelled(text: String, y: Float = 10f, font: FontName = FontName.HELVETICA) =
			document { listOf(label(text, y, font)) }
		val signed = labelled("12 Tf (100 EUR) Tj")
		val more = document { listOf(label("12 Tf (100 EUR) Tj"), label("9 Tf (No) Tj", 70f)) }

		expect("nothing", signed, labelled("12 Tf (100 EUR) Tj"), changed = false)
		expect("a letter", signed, labelled("12 Tf (900 EUR) Tj"), changed = true)
		expect("the size", signed, labelled("11 Tf (100 EUR) Tj"), changed = true)
		expect("the colour", signed, labelled("12 Tf 0.5 g (100 EUR) Tj"), changed = true)
		expect("the font", signed, labelled("12 Tf (100 EUR) Tj", font = FontName.COURIER), changed = true)
		expect("the place", signed, labelled("12 Tf (100 EUR) Tj", y = 12f), changed = true)
		expect("the text is gone", signed, document { emptyList() }, changed = true)
		expect("there was no text", labelled("12 Tf () Tj"), signed, changed = true)
		expect("text was added on top", signed, more, changed = false)
		expect(
			"text that cannot be seen", labelled("12 Tf 3 Tr (100 EUR) Tj"), labelled("12 Tf 3 Tr (900 EUR) Tj"),
			changed = true, seen = false,
		)
	}

	test("a signature in an empty field changes the look only of a field that showed something") {
		/** A document with a signature field at the side whose look holds [look], and which is signed if [isSigned]. */
		fun field(look: String?, isSigned: Boolean) = document {
			val field = PDAnnotationWidget().apply {
				if (look != null) appearance = stamp(10f, "1").appearance
				rectangle = PDRectangle(100f, 10f, 60f, 20f)
				cosObject.setItem(COSName.FT, COSName.SIG)
				cosObject.setString(COSName.T, "Signature")
				if (isSigned) cosObject.setItem(COSName.V, COSDictionary().apply { setItem(COSName.TYPE, COSName.SIG) })
			}
			if (look != null) {
				field.normalAppearanceStream.contentStream.createOutputStream(COSName.FLATE_DECODE)
					.use { it.write(look.encodeToByteArray()) }
			}
			listOf(stamp(60f, "0.2"), field)
		}
		val signed = field("0.3 g 5 5 9 9 re f", isSigned = true)

		listOf(null, "", "q Q", "% DSBlank").forEach { look ->
			expect("a field with the look $look", field(look, isSigned = false), signed, changed = false)
		}
		expect("a field that said to sign here", field("0.9 g 0 0 9 9 re f", false), signed, changed = true)
	}

	test("a signature in an empty field that is above its annotation changes nothing, unlike a change of the field") {
		/** The annotation at [y] with [entries], below the field [name] with a signature that has [look], if any. */
		fun PDDocument.place(
			name: String,
			y: Float,
			look: String?,
			vararg entries: Pair<String, String>,
		): PDAnnotation {
			val field = COSDictionary().apply {
				setItem(COSName.FT, COSName.SIG)
				setString(COSName.T, name)
				if (look != null) setItem(COSName.V, COSDictionary().apply { setItem(COSName.TYPE, COSName.SIG) })
			}
			return PDAnnotationWidget().apply {
				if (look != null) appearance = stamp(10f, look).appearance
				rectangle = PDRectangle(100f, y, 60f, 20f)
				cosObject.setItem(COSName.PARENT, field)
				entries.forEach { (key, value) -> cosObject.setString(key, value) }
			}
		}

		/** A document with a stamp and one such place. */
		fun below(look: String?, vararg entries: Pair<String, String>) =
			document { listOf(stamp(60f, "0.2"), place("Signature", 10f, look, *entries)) }

		/** A document with two such places, of which the second is there if [isWhole]. */
		fun two(look: String?, isWhole: Boolean = true) = document {
			listOfNotNull(place("Seller", 10f, look), if (isWhole) place("Buyer", 40f, null) else null)
		}

		expect("a signature", below(null), below("0.3"), changed = false, seen = true)
		expect("the same signature", below("0.3"), below("0.3"), changed = false)
		expect("another look of it", below("0.3"), below("0.4"), changed = true)
		expect("a field that is still empty", below(null), below(null, "TU" to "Buyer"), changed = true, seen = false)
		expect("a signature in one of two", two(null), two("0.3"), changed = false, seen = true)
		expect("the other one is gone", two(null), two("0.3", isWhole = false), changed = true)
	}

	test("another value in a form field changes a page, even if DSS draws nothing for it") {
		/** A document with a text field that has no look, and that has the value [value] if there is one. */
		fun field(value: String?) = document {
			val field = PDAnnotationWidget().apply {
				rectangle = PDRectangle(100f, 10f, 60f, 20f)
				cosObject.setItem(COSName.FT, COSName.TX)
				value?.let { cosObject.setString(COSName.V, it) }
			}
			listOf(field)
		}

		expect("the same value", field("100"), field("100"), changed = false)
		expect("another value", field("100"), field("900"), changed = true, seen = false)
		expect("a value in an empty field", field(null), field("100"), changed = true, seen = false)
	}

	test("all pages are compared, also those of a document of more than ten") {
		/** A document of 12 pages, of which those numbered in [dark] are darker. */
		fun document(vararg dark: Int) = pdf {
			for (number in 1..12) page("${if (number in dark) "0.2" else "0.8"} g 0 0 9 9 re f")
		}

		PageComparison().differences(document(), document()).shouldBeEmpty()
		PageComparison().differences(document(), document(1, 11, 12)) shouldContainExactly listOf(1, 11, 12)
		DefaultPdfDifferencesFinder().differences(document(), document(1, 11, 12)).shouldBeEmpty()
	}

	test("one comparison takes each state of the document for itself") {
		val states = listOf("0.2", "0.4", "0.6").map { gray -> document { listOf(stamp(10f, gray)) } }
		val hidden = pdf {
			val layer = PDOptionalContentGroup("Hidden")
			documentCatalog.ocProperties = PDOptionalContentProperties().apply {
				addGroup(layer)
				setGroupEnabled(layer, false)
			}
			page(square).resources = PDResources().apply { put(COSName.getPDFName("L"), layer) }
		}
		val comparison = PageComparison()

		spyk(PdfBoxDocumentReader(InMemoryDocument(states[1]))).use { final ->
			states.map { state ->
				PdfBoxDocumentReader(InMemoryDocument(state)).use { signed ->
					comparison.getVisualDifferences(signed, final).map { it.page }
				}
			} shouldContainExactly listOf(listOf(1), emptyList(), listOf(1))
			verify(exactly = 1) { final.pdDocument }
		}
		comparison.differences(states[2], states[2]).shouldBeEmpty()
		comparison.differences(states[1], states[2]) shouldContainExactly listOf(1)
		comparison.differences(hidden, hidden).shouldBeEmpty()
	}

	/**
	 * A PDF of two pages, where the font of the first refers to an object that refers to another, too deep, and which
	 * also has [entries] in its catalog. The object 5 is the first of them.
	 */
	fun tooDeep(entries: String = ""): ByteArray = buildString {
		val offsets = mutableListOf<Int>()
		append("%PDF-1.7\n")
		val page = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 100]"
		val objects = listOf(
			"<</Type/Catalog/Pages 2 0 R$entries>>", "<</Type/Pages/Count 2/Kids[3 0 R 4 0 R]>>",
			"$page/Resources<</Font<</F 5 0 R>>>>>>", "$page>>",
		) + (6..20_000).map { "<</Next $it 0 R>>" } + "<<>>"
		objects.forEachIndexed { index, content ->
			offsets += length
			append("${index + 1} 0 obj$content endobj\n")
		}
		val table = length
		append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
		offsets.forEach { append("${it.toString().padStart(10, '0')} 00000 n \n") }
		append("trailer<</Size ${objects.size + 1}/Root 1 0 R>>\nstartxref\n$table\n%%EOF")
	}.encodeToByteArray()

	test("a page that cannot be read in one of the states, or in both, counts as changed, unlike the page after it") {
		val deep = tooDeep()
		val whole = pdf { repeat(2) { page(square) } }

		/** [whole] in a reader that cannot get at the first page. */
		fun damaged() = spyk(PdfBoxDocumentReader(InMemoryDocument(whole))) {
			every { getPDPage(1) } throws IOException("damaged")
		}

		/** [whole] in a reader that can get at both pages. */
		fun intact() = PdfBoxDocumentReader(InMemoryDocument(whole))

		PageComparison().differences(deep, deep) shouldContainExactly listOf(1)
		listOf(damaged() to damaged(), intact() to damaged(), damaged() to intact()).forEach { (signed, final) ->
			signed.use {
				final.use { PageComparison().getVisualDifferences(signed, final).map { it.page } } shouldBe listOf(1)
			}
		}
	}

	test("what the document carries is compared with each state, and counts as changed when it cannot be read") {
		/** What [this] finds to be changed in [final] of what [signed] carries. */
		fun PageComparison.carried(signed: ByteArray, final: ByteArray): Set<CarriedPart> {
			differences(signed, final)
			return changedParts
		}

		/** A PDF of one page with an attachment that has [description]. */
		fun attached(description: String) = pdf {
			page(square)
			documentCatalog.names = PDDocumentNameDictionary(documentCatalog).apply {
				embeddedFiles = PDEmbeddedFilesNameTreeNode().apply {
					names = mapOf("a" to PDComplexFileSpecification().apply { fileDescription = description })
				}
			}
		}
		val comparison = PageComparison()

		comparison.carried(attached("1"), attached("1")).shouldBeEmpty()
		comparison.carried(attached("1"), attached("2")) shouldBe setOf(CarriedPart.ATTACHMENTS)
		comparison.carried(attached("2"), attached("2")).shouldBeEmpty()
		tooDeep("/AF[5 0 R]").let { comparison.carried(it, it) } shouldBe CarriedPart.entries.toSet()
		comparison.carried(attached("1"), tooDeep("/AF[5 0 R]")) shouldBe CarriedPart.entries.toSet()
	}
})
