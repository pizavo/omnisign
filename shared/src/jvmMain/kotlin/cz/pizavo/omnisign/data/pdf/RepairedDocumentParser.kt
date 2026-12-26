package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.pdfparser.PDFObjectStreamParser
import org.apache.pdfbox.pdfparser.PDFParser
import org.apache.pdfbox.pdfparser.XrefTrailerResolver
import org.apache.pdfbox.pdmodel.PDDocument
import java.io.IOException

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
 *   added since, signatures among it. The same happens to a state in between when a cross-reference names the wrong
 *   place for the one before it ([MissedObjects]). When PDFBox finds none and searches the file for the objects, it can
 *   miss that the document is encrypted, take the catalog of an older state, or drop the object at which the file ends.
 * - The update hides what PDFBox shows. When there is no cross-reference before it that it could name, nobody finds
 *   the objects any more that are packed into a stream with others, as the list of the pages usually is. And the
 *   objects it adds take the numbers of those that no cross-reference lists, if these are above all that are listed.
 *
 * @param unlisted The objects that the document refers to, but that no cross-reference lists ([CountingParser.count]).
 */
internal class RepairedDocumentParser(private val pdf: ByteArray, private val unlisted: UnlistedObjects) :
	PDFParser(WorkCheckingBytes(pdf)) {

	private val file = PdfText(pdf)
	private val sections = mutableMapOf<Long, COSDictionary>()
	private var hasPackedObjects = false

	/** What the objects count towards that are read now, or `null` where [CountingParser] has counted them. */
	private var meter: ObjectMeter? = null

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
			unlisted.found.any { it.number > document.document.highestXRefObjectNumber }

	/**
	 * Whether the file has something that PDFBox misses in the [document] it shows.
	 *
	 * [CountingParser] counts only what a cross-reference or a reference leads to. What this reads besides, and what it
	 * keeps of the file, is held to the limit of the objects by itself, as all of it is dropped again.
	 *
	 * @throws ObjectsTooLargeException When it takes too much.
	 */
	private fun showsLessThanThereIs(document: PDDocument): Boolean {
		val isMissing = UnpackingBudget.current?.countAlone { missesAny(document, it) }
			?: missesAny(document, ObjectMeter(Long.MAX_VALUE))
		meter = null
		return isMissing
	}

	/** Whether PDFBox misses a trailer, a state or an object of the [document] it shows, counted by [meter]. */
	private fun missesAny(document: PDDocument, meter: ObjectMeter): Boolean {
		this.meter = meter
		if (NOWHERE in sections) {
			return missesTrailer(document) || missesObjects(document, meter, chain = emptyList(), beside = emptyList())
		}
		val chain = sections.map { (place, trailer) -> CrossReference.of(file, place.toInt(), trailer, meter) }
		val beside = sections.values.map { it.getLong(COSName.XREF_STM) }
		return hasNewerState(document.document.xrefTable.values + beside) ||
			missesObjects(document, meter, chain, beside)
	}

	/** Whether PDFBox, which goes by the cross-references in [chain], misses objects of the [document] it shows. */
	private fun missesObjects(
		document: PDDocument,
		meter: ObjectMeter,
		chain: List<CrossReference>,
		beside: List<Long>,
	): Boolean = MissedObjects(file, document.document, chain, beside, unlisted, meter, ::numbersPackedAt).any()

	override fun parseDirObject(): COSBase? = super.parseDirObject().also { meter?.add(it) }

	override fun parseCOSName(): COSName? = super.parseCOSName().also { name -> name?.let { meter?.addName(it) } }

	/** Count the stream with [dictionary] before PDFBox decrypts it, as the document keeps the data from then on. */
	override fun parseCOSStream(dictionary: COSDictionary): COSStream =
		super.parseCOSStream(dictionary).also { meter?.addDataOf(it) }

	/** Count what [stream] takes besides its dictionary. */
	private fun ObjectMeter.addDataOf(stream: COSStream) =
		addStream(stream.length, isDecrypted = securityHandler != null)

	/**
	 * The numbers of the objects in the stream that begins with [beginning], or none if it cannot be read. Stream and
	 * numbers are dropped before the next stream is read, so each stream may take as much as all objects.
	 */
	private fun numbersPackedAt(beginning: ObjectBeginning): Set<Long> = try {
		source.seek(beginning.end.toLong())
		(parseDirObject() as? COSDictionary)?.let { super.parseCOSStream(it) }?.use { stream ->
			UnpackingBudget.current?.countAlone {
				it.addPacked(stream)
				it.addDataOf(stream)
			}
			securityHandler?.decryptStream(stream, beginning.number, beginning.generation.toLong())
			PDFObjectStreamParser(stream, document).readObjectNumbers().keys
		}.orEmpty()
	} catch (_: IOException) {
		emptySet()
	}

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
		val last = sections.keys.max()
		val known = (sections.keys + places).filter { it >= last }.mapTo(mutableSetOf()) { file.skipBlanks(it.toInt()) }
		val end = String(pdf, last.toInt(), pdf.size - last.toInt(), Charsets.ISO_8859_1)
		return BEGINNING.findAll(end).any { last.toInt() + it.range.first !in known }
	}

	/** The cross-references PDFBox goes by, which notes where each of them is, and the trailer of each. */
	private inner class Sections : XrefTrailerResolver() {

		private var last = NOWHERE

		override fun nextXrefObj(startBytePos: Long, type: XRefType) {
			last = startBytePos
			sections[last] = COSDictionary()
			super.nextXrefObj(startBytePos, type)
		}

		override fun setTrailer(trailer: COSDictionary) {
			sections[last] = trailer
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
