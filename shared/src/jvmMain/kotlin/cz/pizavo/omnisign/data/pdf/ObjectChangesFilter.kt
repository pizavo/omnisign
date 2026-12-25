package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.pdf.PAdESConstants
import eu.europa.esig.dss.pdf.PdfSimpleObject
import eu.europa.esig.dss.pdf.modifications.ObjectModification
import eu.europa.esig.dss.pdf.modifications.PdfObjectModificationsFilter

/**
 * DSS's filter for what it found changed in a document, which does not overlook that a file is another one.
 *
 * DSS leaves out every changed `/F`, as programs change the flags of an annotation when they sign a document. A file
 * has its name and its data under the same key, though: the program that an action starts, for example, or the place
 * a form is sent to. Here only a change of flags is left out, which are a number.
 */
internal class ObjectChangesFilter : PdfObjectModificationsFilter() {

	override fun skipChange(objectModification: ObjectModification): Boolean =
		super.skipChange(objectModification) && !objectModification.isOfFile()

	/** Whether this is a change of what is a file in one of the two states. */
	private fun ObjectModification.isOfFile(): Boolean =
		objectTree.lastKey == PAdESConstants.ANNOT_FLAG &&
			listOfNotNull(originalObject, finalObject).any { (it as? PdfSimpleObject)?.value !is Number }
}
