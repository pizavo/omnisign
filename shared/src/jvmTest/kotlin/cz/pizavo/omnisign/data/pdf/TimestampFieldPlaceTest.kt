package cz.pizavo.omnisign.data.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField

/**
 * Verifies on which page [placeFieldOf] puts the field of a document timestamp, and that it leaves the document alone
 * wherever PDFBox's own choice, the first page, is right or nothing better is known.
 */
class TimestampFieldPlaceTest : FunSpec({

	/** A document of three pages with an empty form and no annotations. */
	fun document(): PDDocument = autoClose(PDDocument()).apply {
		repeat(3) { addPage(PDPage()) }
		documentCatalog.acroForm = PDAcroForm(this)
	}

	/**
	 * Add a field to this document, on the page with the index [page], whose signature covers what is before [end]. The
	 * page lists it when it is [listed], and it names the page when it is [linked]. With no [end] it is not signed.
	 */
	fun PDDocument.withField(page: Int, end: Int?, listed: Boolean = true, linked: Boolean = true): PDDocument = apply {
		val field = PDSignatureField(documentCatalog.acroForm)
		if (end != null) field.setValue(PDSignature().apply { byteRange = intArrayOf(0, end - 1, end, 1) })
		val widget = field.widgets.single()
		if (linked) widget.page = getPage(page)
		if (listed) getPage(page).apply { annotations = annotations.apply { add(widget) } }
		documentCatalog.acroForm.apply { fields = fields.apply { add(field) } }
	}

	/** The indices of the pages that list the field of [timestamp]. */
	fun PDDocument.pagesOf(timestamp: PDSignature): List<Int> = pages.withIndex().filter { (_, page) ->
		page.annotations.any { it.cosObject.getDictionaryObject(COSName.V) === timestamp.cosObject }
	}.map { it.index }

	/** The fields of this document's form that hold [timestamp]. */
	fun PDDocument.fieldsOf(timestamp: PDSignature): List<PDSignatureField> =
		signatureFields.filter { it.cosObject.getDictionaryObject(COSName.V) === timestamp.cosObject }

	/** Check that a timestamp added to [document] leaves it as it is, for PDFBox to choose the first page. */
	fun shouldStayWithPdfBox(document: PDDocument) {
		val timestamp = PDSignature()

		document.placeFieldOf(timestamp)

		document.pagesOf(timestamp).shouldBeEmpty()
		document.fieldsOf(timestamp).shouldBeEmpty()
	}

	test("the field goes on the page of the earliest signature, whatever the order of the fields") {
		val document = document().withField(page = 1, end = 900).withField(page = 2, end = 300)
			.withField(page = 1, end = 600)
		document.pages.forEach { it.cosObject.isNeedToBeUpdated = false }
		val timestamp = PDSignature()

		document.placeFieldOf(timestamp)

		document.pagesOf(timestamp) shouldContainExactly listOf(2)
		document.getPage(0).cosObject.getDictionaryObject(COSName.ANNOTS).shouldBeNull()
		val field = document.fieldsOf(timestamp).single()
		field.widgets.single().page?.cosObject shouldBe document.getPage(2).cosObject
		document.signatureFields.map { it.partialName }.toSet() shouldHaveSize 4
		document.pages.map { it.cosObject.isNeedToBeUpdated } shouldBe listOf(false, false, true)
	}

	test("an annotation on the page of the signature stays there") {
		val document = document()
		val link = PDAnnotationLink()
		document.getPage(1).annotations = listOf(link)
		document.withField(page = 1, end = 300)
		val timestamp = PDSignature()

		document.placeFieldOf(timestamp)

		document.getPage(1).annotations.map { it.cosObject }.take(1).single() shouldBe link.cosObject
		document.getPage(1).annotations shouldHaveSize 3
	}

	test("a later signature decides when the earliest one is on no page") {
		val document = document().withField(page = 1, end = 300, listed = false).withField(page = 2, end = 600)
		val timestamp = PDSignature()

		document.placeFieldOf(timestamp)

		document.pagesOf(timestamp) shouldContainExactly listOf(2)
	}

	test("a first page that has annotations keeps the field") {
		val document = document().withField(page = 1, end = 300)
		document.getPage(0).annotations = listOf(PDAnnotationLink())

		shouldStayWithPdfBox(document)
	}

	test("a first page with an empty list of annotations keeps the field") {
		val document = document().withField(page = 1, end = 300)
		document.getPage(0).cosObject.setItem(COSName.ANNOTS, COSArray())

		shouldStayWithPdfBox(document)
	}

	test("a field that is not signed says nothing of where to put another one") {
		shouldStayWithPdfBox(document().withField(page = 1, end = null))
	}

	test("a signature whose byte range is no byte range says nothing either") {
		val document = document().withField(page = 1, end = 300)
		document.signatureFields.single().signature!!.cosObject.setItem(COSName.BYTERANGE, COSArray())

		shouldStayWithPdfBox(document)
	}

	test("a signature that does not name its page, or whose page does not list it, says nothing either") {
		shouldStayWithPdfBox(document().withField(page = 1, end = 300, linked = false))
		shouldStayWithPdfBox(document().withField(page = 1, end = 300, listed = false))
	}

	test("a page with an annotation that PDFBox cannot read is not written anew without it") {
		val document = document().withField(page = 1, end = 300)
		document.getPage(1).cosObject.getCOSArray(COSName.ANNOTS).add(COSInteger.ONE)

		shouldStayWithPdfBox(document)
	}

	test("a document without a form or without pages is left alone") {
		shouldStayWithPdfBox(autoClose(PDDocument()).apply { addPage(PDPage()) })
		shouldStayWithPdfBox(autoClose(PDDocument()).apply { documentCatalog.acroForm = PDAcroForm(this) })
	}
})
