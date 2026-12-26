package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSObjectKey

/**
 * The objects that a document refers to although no cross-reference of it lists them, of which there are none in a
 * sound one ([CountingParser.count]).
 *
 * @property found Those that the document has. PDFBox finds the ones that are not packed by searching the file.
 * @property missing Those that it does not have, as far as PDFBox can tell.
 */
internal data class UnlistedObjects(val found: Set<COSObjectKey>, val missing: Set<COSObjectKey>) {

	companion object {
		/** What there is of them in a document that lists all it refers to. */
		val NONE = UnlistedObjects(emptySet(), emptySet())
	}
}
