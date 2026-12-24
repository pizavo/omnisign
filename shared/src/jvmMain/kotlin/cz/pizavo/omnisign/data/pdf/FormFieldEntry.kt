package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget

/**
 * The entry [key] of the form field this annotation shows, from the annotation itself or else from the nearest field
 * above it that has one. Fields that are above each other in a loop are asked once.
 */
private fun PDAnnotation.fieldEntry(key: COSName): COSBase? {
	val asked = mutableSetOf<COSDictionary>()
	return generateSequence(cosObject) { it.getCOSDictionary(COSName.PARENT) }.takeWhile(asked::add)
		.firstNotNullOfOrNull { it.getDictionaryObject(key) }
}

/** Whether this annotation shows a form field that is there to be filled in, and not to be signed. */
internal fun PDAnnotation.isFillable(): Boolean =
	this is PDAnnotationWidget && fieldEntry(COSName.FT) != COSName.SIG

/**
 * What a program that draws a form field from its value instead of its look draws this annotation from: the value, the
 * value with its formatting, and the texts a list shows for its values. Each is `null` where there is none.
 */
internal fun PDAnnotation.fieldValues(): List<COSBase?> =
	listOf(COSName.V, COSName.RV, COSName.OPT).map(::fieldEntry)
