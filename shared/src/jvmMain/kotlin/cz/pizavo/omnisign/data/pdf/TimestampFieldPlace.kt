package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField

/**
 * Give the document [timestamp], which is about to be added to this document, a field on the page of the earliest
 * signature, if the first page has no annotations yet.
 *
 * PDFBox puts the field of an invisible signature on the first page, unless the document has a field for it already,
 * whose rectangle and appearance it then fills in all the same. A document timestamp is no change of a document that
 * was certified with no changes allowed, and yet the first annotation of a page is one for DSS, and may be for other
 * programs: the page itself has to name a list of annotations then. The page that shows the earliest signature has
 * one, so one more field there changes nothing but that list.
 *
 * All else stays as PDFBox does it: a first page with annotations, or a list of them that is empty, gets the field,
 * and so does one without when no signature is on a page that its own field names.
 */
internal fun PDDocument.placeFieldOf(timestamp: PDSignature) {
	val form = documentCatalog.getAcroForm(null) ?: return
	val page = pageOfEarliestSignature() ?: return
	val field = PDSignatureField(form).apply { setValue(timestamp) }
	val widget = field.widgets.first().also { it.page = page }
	form.fields.add(field)
	page.annotations = page.annotations.apply { add(widget) }
}

/** The page that shows the earliest signature of this document, or `null` when the first page has annotations. */
private fun PDDocument.pageOfEarliestSignature(): PDPage? {
	if (numberOfPages == 0 || getPage(0).cosObject.getCOSArray(COSName.ANNOTS) != null) return null
	return signatureFields
		.mapNotNull { field -> field.signature?.byteRange?.takeIf { it.size == BYTE_RANGE }?.let { it[2] to field } }
		.sortedBy { (end, _) -> end }
		.firstNotNullOfOrNull { (_, field) -> field.widgets.firstNotNullOfOrNull { it.pageShowingIt() } }
}

/** The page this names as its own, if that lists this among annotations to which another one can be added. */
private fun PDAnnotationWidget.pageShowingIt(): PDPage? = page?.takeIf { page ->
	val listed = page.cosObject.getCOSArray(COSName.ANNOTS)
	listed != null && listed.size() == page.annotations.size &&
		(0 until listed.size()).any { listed.getObject(it) === cosObject }
}

/** How many numbers a byte range has: the start and the length of what is signed before and after the signature. */
private const val BYTE_RANGE = 4
