package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdfparser.PDFParser

/**
 * Reads [pdf] as PDFBox reads it, to tell whether the document is signed and whether it would lose objects to an
 * incremental update, which is how signing and extending add to a document.
 *
 * PDFBox opens a document whose end is cut off, or lies too far from the end of the file to be found, by searching the
 * file for its objects. An update of such a document ends with a cross-reference of the new objects alone, as there is
 * none before it to name. Whoever opens the result goes by that one. PDFBox then still finds an old object that stands
 * by itself, but none that is packed into a stream with others, as the list of the pages usually is.
 */
internal class RepairedDocumentParser(pdf: ByteArray) : PDFParser(WorkCheckingBytes(pdf)) {

	private var hasPackedObjects = false

	/**
	 * The outline of the document.
	 *
	 * @throws java.io.IOException when PDFBox cannot open the document, as when it is encrypted or damaged beyond
	 *   repair.
	 */
	fun outline(): DocumentOutline = parse().use {
		DocumentOutline(
			losesObjectsInUpdate = it.document.startXref == NO_CROSS_REFERENCE && hasPackedObjects,
			isSigned = it.signatureFields.any { field -> field.cosObject.getCOSDictionary(COSName.V) != null },
		)
	}

	/** Look for packed objects, whose place is a negative number, before PDFBox drops the table that has them all. */
	override fun resetTrailerResolver(): Boolean {
		hasPackedObjects = xrefTrailerResolver.xrefTable.values.any { it < 0 }
		return super.resetTrailerResolver()
	}

	private companion object {
		/** Where PDFBox says the cross-reference is when it found none. */
		const val NO_CROSS_REFERENCE = 0L
	}
}
