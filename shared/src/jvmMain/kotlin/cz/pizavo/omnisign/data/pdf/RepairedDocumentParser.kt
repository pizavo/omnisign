package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.pdfparser.PDFParser
import org.apache.pdfbox.pdfparser.XrefTrailerResolver
import org.apache.pdfbox.pdmodel.PDDocument

/**
 * Reads [pdf] as PDFBox reads it, to tell whether the document is signed, whether it has anything that can forbid a
 * new signature, and whether it would lose something to an incremental update, which is how signing and extending add
 * to a document.
 *
 * PDFBox opens many a damaged document as if nothing were wrong with it, and an update builds on what PDFBox shows of
 * it. Such a document loses something in either of two ways:
 *
 * - The file has more than PDFBox shows, and whoever opens the result goes by what the update builds on. PDFBox may go
 *   by an older cross-reference than the last, as when the document names the wrong place for it, and so miss what was
 *   added since, signatures among it. When it finds none and searches the file for the objects, it can miss that the
 *   document is encrypted, or take the catalog of an older state.
 * - The update hides what PDFBox shows. When there is no cross-reference before it that it could name, nobody finds
 *   the objects any more that are packed into a stream with others, as the list of the pages usually is. And the
 *   objects it adds take the numbers of those that no cross-reference lists, if these are above all that are listed.
 *
 * @param unlisted The objects that the document refers to and has, but that no cross-reference lists
 *   ([CountingParser.count]).
 */
internal class RepairedDocumentParser(private val pdf: ByteArray, private val unlisted: Set<COSObjectKey>) :
	PDFParser(WorkCheckingBytes(pdf)) {

	private val sections = mutableSetOf<Long>()
	private val partsOfSections = mutableSetOf<Long>()
	private var hasPackedObjects = false

	init {
		xrefTrailerResolver = Sections()
	}

	/**
	 * The outline of the document.
	 *
	 * @throws java.io.IOException when PDFBox cannot open the document, as when it is encrypted or damaged beyond
	 *   repair.
	 */
	fun outline(): DocumentOutline = parse().use {
		val isSigned = it.signatureFields.any { field -> field.cosObject.getCOSDictionary(COSName.V) != null }
		DocumentOutline(
			losesObjectsInUpdate = showsLessThanThereIs(it) || hidesObjectsInUpdate(it),
			isSigned = isSigned,
			mayForbidSignature =
				isSigned || it.isEncrypted || it.documentCatalog.cosObject.containsKey(COSName.PERMS),
		)
	}

	/** Look for packed objects, whose place is a negative number, before PDFBox drops the table that has them all. */
	override fun resetTrailerResolver(): Boolean {
		hasPackedObjects = xrefTrailerResolver.xrefTable.values.any { it < 0 }
		return super.resetTrailerResolver()
	}

	/** Whether an update would hide something of what PDFBox shows as [document]. */
	private fun hidesObjectsInUpdate(document: PDDocument): Boolean =
		document.document.startXref == NOWHERE && hasPackedObjects ||
			unlisted.any { it.number > document.document.highestXRefObjectNumber }

	/** Whether the file has something that PDFBox misses in the [document] it shows. */
	private fun showsLessThanThereIs(document: PDDocument): Boolean =
		if (NOWHERE in sections) missesTrailer(document) else hasNewerState(document.document.xrefTable.values)

	/**
	 * Whether the last trailer in the file names another catalog than that of [document], or any names an encryption
	 * the document does not have. A trailer is never packed nor encrypted, so its text tells.
	 */
	private fun missesTrailer(document: PDDocument): Boolean {
		val text = pdf.toString(Charsets.ISO_8859_1)
		val shown = document.document.trailer.getCOSObject(COSName.ROOT)?.key
		val last = ROOT.findAll(text).lastOrNull()?.destructured
			?.let { (number, generation) -> COSObjectKey(number.toLong(), generation.toInt()) }
		return last != null && last != shown || !document.isEncrypted && ENCRYPTION in text
	}

	/**
	 * Whether another cross-reference comes after all that PDFBox goes by, or an object that is not at one of the
	 * [places] they list. The last thing in a sound document is the cross-reference with which its last state ends.
	 */
	private fun hasNewerState(places: Collection<Long>): Boolean {
		val last = sections.max()
		val known = (sections + partsOfSections + places).filter { it >= last }.mapTo(mutableSetOf(), ::skipBlanks)
		val text = String(pdf, last.toInt(), pdf.size - last.toInt(), Charsets.ISO_8859_1)
		return BEGINNING.findAll(text).any { last + it.range.first !in known }
	}

	/** Where the text begins that PDFBox finds at [place], before which it accepts blanks. */
	private fun skipBlanks(place: Long): Long =
		(place until pdf.size).firstOrNull { !isWhitespace(pdf[it.toInt()].toInt()) } ?: place

	/** The cross-references PDFBox goes by, which notes where each of them is, and where one has a second part. */
	private inner class Sections : XrefTrailerResolver() {

		override fun nextXrefObj(startBytePos: Long, type: XRefType) {
			sections += startBytePos
			super.nextXrefObj(startBytePos, type)
		}

		override fun setTrailer(trailer: COSDictionary) {
			partsOfSections += trailer.getLong(COSName.XREF_STM)
			super.setTrailer(trailer)
		}
	}

	private companion object {
		/** Where PDFBox says that the cross-reference is when it found none and searched the file for the objects. */
		const val NOWHERE = 0L

		/** How a trailer names the catalog. */
		val ROOT = Regex("""/Root\s+(\d{1,10})\s+(\d{1,5})\s+R""")

		/** How a trailer names the encryption. */
		val ENCRYPTION = Regex("""/Encrypt\s*(<<|\d)""")

		/** What a cross-reference table or an object begins with. */
		val BEGINNING = Regex("""(?<=\s)xref(?=\s)|(?<!\d)\d{1,10}\s+\d{1,5}\s+obj""")
	}
}
