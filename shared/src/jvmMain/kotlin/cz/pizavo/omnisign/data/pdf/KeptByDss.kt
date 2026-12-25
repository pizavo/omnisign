package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSString

/**
 * Tells [meter] of what DSS makes of the objects of a document and keeps. That is a copy of each text of a signature,
 * which its signed data is one of, of the name of a field that has a value, and of the names of the annotations on a
 * page, and an entry for each page that only one of two states of the document has.
 *
 * PDFBox keeps a text once, however many objects refer to it. DSS copies it for each of them, so a text of a megabyte
 * that a hundred signatures share takes some hundred megabytes. How many pages there are DSS takes from the number the
 * document gives, whether it has that many or not.
 */
internal class KeptByDss(private val meter: ObjectMeter) {

	private val noted = mutableListOf<COSDictionary>()

	/** Everything that was read and that DSS makes something of. */
	val sources: List<COSDictionary> get() = noted

	/** Take note of [item], which has just been read, if DSS makes something of it. */
	fun note(item: COSBase?) {
		if (item is COSDictionary && MARKS.any(item::containsKey)) noted += item
	}

	/**
	 * Count what DSS makes of [source], once all that it refers to can be read.
	 *
	 * @throws ObjectsTooLargeException When it is too much.
	 */
	fun count(source: COSDictionary) {
		if (source.containsKey(COSName.BYTERANGE)) OF_SIGNATURE.forEach { count(source.getItem(it), mutableSetOf()) }
		if (source.containsKey(COSName.V)) count(source.getItem(COSName.T), mutableSetOf())
		source.getCOSArray(COSName.ANNOTS)?.forEach { annotation ->
			(annotation.resolved() as? COSDictionary)?.let { count(it.getItem(COSName.T), mutableSetOf()) }
		}
		source.getCOSDictionary(COSName.PAGES)?.let { meter.add(PAGE * maxOf(0, it.getInt(COSName.COUNT, 0))) }
	}

	/** Count a copy of every text in [item]. What holds it is gone through once, as [passed] tells. */
	private fun count(item: COSBase?, passed: MutableSet<COSBase>) {
		when (val value = item.resolved()) {
			is COSString -> meter.add(COPY + COPIES * value.bytes.size)
			is COSArray -> if (passed.add(value)) value.forEach { count(it, passed) }
			is COSDictionary -> if (passed.add(value)) {
				value.entrySet().filter { it.key != DATA }.forEach { count(it.value, passed) }
			}
		}
	}

	/** What this refers to, if it is a reference, or else itself. */
	private fun COSBase?.resolved(): COSBase? = if (this is COSObject) `object` else this

	private companion object {
		/** What a dictionary has that DSS makes something of: a signature, a field, a page and the document itself. */
		val MARKS = listOf(COSName.BYTERANGE, COSName.V, COSName.ANNOTS, COSName.PAGES)

		/** The entries of a signature that DSS copies the texts of. */
		val OF_SIGNATURE = listOf(
			COSName.CONTENTS, COSName.NAME, COSName.REASON, COSName.LOCATION, COSName.CONTACT_INFO, COSName.REFERENCE,
		)

		/** The entry through which a signature refers to the whole document. */
		val DATA: COSName = COSName.getPDFName("Data")

		/** What a copy takes besides the text. */
		const val COPY = 64L

		/** How many times its size a text is kept, of which the signed data takes the most, being parsed as well. */
		const val COPIES = 4L

		/** What a page takes that one state of the document lacks, with its number in the reports. */
		const val PAGE = 256L
	}
}
