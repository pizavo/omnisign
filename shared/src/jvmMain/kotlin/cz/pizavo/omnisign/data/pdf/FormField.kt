package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget

/**
 * The form field that [annotation] shows, if it shows one. A field takes most of what it lacks from those above it, and
 * the annotation says itself which one that is. [FieldTree] finds what is above it the other way round.
 */
internal class FormField(private val annotation: PDAnnotation) {

	/**
	 * The annotation, which can be the field itself, and all fields above it, the nearest first. Any annotation that
	 * says so has some, as it need not be of the kind that shows a field for every program to take it for one. Only
	 * the window of a comment has the comment there instead.
	 */
	val levels: List<COSDictionary> = levels()

	/** The name of the field in the form, which the fields above it are part of. */
	val name: String get() = levels.mapNotNull { it.getString(COSName.T) }.asReversed().joinToString(".")

	/** Whether the field is there to be signed. */
	val isSignature: Boolean get() = annotation is PDAnnotationWidget && entry(COSName.FT) == COSName.SIG

	/** Whether somebody signed in the field. */
	val isSigned: Boolean get() = isSignature && entry(COSName.V) != null

	/** The entry [key] of the field, its own or else that of the nearest field above it that has one. */
	fun entry(key: COSName): COSBase? = levels.firstNotNullOfOrNull { it.getDictionaryObject(key) }

	/**
	 * Find the [levels]. Fields that are above each other in a loop are there once. Each counts towards the computing
	 * time of the document, as there can be many above each of many annotations.
	 */
	private fun levels(): List<COSDictionary> {
		val work = DocumentWork.current()
		val found = mutableSetOf<COSDictionary>()
		var level: COSDictionary? = annotation.cosObject
		while (level != null && found.add(level)) {
			work?.step()
			level = if (annotation is PDAnnotationPopup) null else level.getCOSDictionary(COSName.PARENT)
		}
		return found.toList()
	}
}
