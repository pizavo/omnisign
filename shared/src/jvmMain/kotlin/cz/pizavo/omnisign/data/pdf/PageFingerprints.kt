package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSBoolean
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFreeText
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import java.util.IdentityHashMap

/**
 * Tells two states of a page of [document] apart by what the page is drawn from. A page with the same fingerprints as
 * another looks the same, so neither has to be drawn to know it.
 *
 * An annotation counts with everything it has, and so does the form field it shows, since programs differ in what they
 * draw from it, and much of it shows only when somebody opens a comment, prints the page or types into the field. The
 * exceptions are what a program changes that only signs the document, and what leads elsewhere.
 */
internal class PageFingerprints(document: PDDocument) {

	private val layers = document.documentCatalog.ocProperties
	private val fingerprints = Fingerprints { layers == null || layers.isGroupEnabled(it) }
	private val styles =
		TextStyles(document.documentCatalog.cosObject.getCOSDictionary(COSName.ACRO_FORM), fingerprints)
	private val fieldsAbove = IdentityHashMap<COSDictionary, COSString>()

	/**
	 * The fingerprint of [page] without its annotations, and those of [annotations], in the order they are drawn in.
	 *
	 * @throws java.io.IOException When what the page is drawn from cannot be read.
	 */
	fun of(page: PDPage, annotations: List<PDAnnotation>): List<String> {
		val drawn = COSDictionary().apply {
			setItem(COSName.CONTENTS, page.cosObject.getItem(COSName.CONTENTS))
			setItem(COSName.RESOURCES, page.resources?.cosObject)
		}
		val own = fingerprints.of(page.cropBox.cosArray, COSInteger.get(page.rotation.toLong()), drawn)
		return listOf(own) + annotations.map(::of)
	}

	/** The fingerprint of [annotation], of the form field it shows, and of what its text is drawn with. */
	private fun of(annotation: PDAnnotation): String {
		val field = FormField(annotation)
		val isWidget = annotation is PDAnnotationWidget
		val hasText = isWidget && !field.isSignature || annotation is PDAnnotationFreeText
		val fieldFlags = (field.entry(COSName.FF) as? COSNumber)?.intValue() ?: 0
		return fingerprints.of(
			annotation.shownLook(),
			COSString(fingerprints.of(*annotation.otherLooks().toTypedArray())),
			annotation.rectangle?.cosArray,
			COSInteger.get((annotation.annotationFlags and ONLY_FOR_EDITING.inv()).toLong()),
			COSInteger.get((fieldFlags and READ_ONLY.inv()).toLong()),
			COSBoolean.getBoolean(isWidget || annotation.appearance?.normalAppearance != null),
			entriesOf(annotation.cosObject),
			*(if (hasText) styles.of(field) else emptyList()).toTypedArray(),
			*field.levels.drop(1).map { fieldsAbove.getOrPut(it) { entriesOf(it) } }.toTypedArray(),
		)
	}

	/**
	 * The fingerprint of what [part], an annotation or a form field, has, without what counts otherwise or not at all.
	 * A signature is such a thing, as it is validated by itself.
	 */
	private fun entriesOf(part: COSDictionary): COSString {
		val counted = COSDictionary(part).apply {
			(COMPARED_OTHERWISE + LEADS_ELSEWHERE + HARMLESS).forEach(::removeItem)
			if (getDictionaryObject(COSName.V).let { it is COSDictionary && it !is COSStream }) removeItem(COSName.V)
		}
		return COSString(fingerprints.ofPart(counted) + fingerprints.of(part.getItem(COSName.DR)))
	}

	private companion object {
		/** What [of] looks at for itself. */
		val COMPARED_OTHERWISE = listOf(COSName.AP, COSName.RECT, COSName.F, COSName.FF, COSName.DR)

		/** The page, the fields and the window of an annotation. */
		val LEADS_ELSEWHERE = listOf(COSName.P, COSName.PARENT, COSName.KIDS, COSName.POPUP)

		/** When something was changed last, two ways to refer to it, and whether its window is open at first. */
		val HARMLESS = listOf(COSName.M, COSName.NM, COSName.STRUCT_PARENT, COSName.getPDFName("Open"))

		/** The flags of an annotation that keep people from changing it: that it is read-only or locked. */
		const val ONLY_FOR_EDITING = 64 or 128 or 512

		/** The flag of a field that nobody can fill in, which a program sets when a new signature locks the field. */
		const val READ_ONLY = 1
	}
}
