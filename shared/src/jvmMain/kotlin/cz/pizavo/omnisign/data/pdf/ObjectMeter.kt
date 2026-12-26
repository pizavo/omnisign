package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSString

/**
 * Adds up about how much memory the objects of a document take, and ends the count once that is more than [limit]
 * bytes. Every object also counts towards the computing time of the document.
 */
internal class ObjectMeter(private val limit: Long) {

	private val work = DocumentWork.current()

	/** The bytes counted so far. */
	var counted = 0L
		private set

	/** Whether that is more than there may be. Nothing can be added any more then. */
	val isFull get() = counted > limit

	/**
	 * Count [bytes] more.
	 *
	 * @throws ObjectsTooLargeException When there are too many now.
	 */
	fun add(bytes: Long) {
		work?.step()
		counted += bytes
		if (isFull) throw ObjectsTooLargeException()
	}

	/** Count a stream of [size] bytes that DSS has read and keeps, which takes [copies] times that and a bit more. */
	fun addStream(size: Int, copies: Int) = add(READ_STREAM + copies.toLong() * size)

	/**
	 * Count a stream of [length] bytes that PDFBox has come to in the file, besides its dictionary. PDFBox leaves the
	 * data in the file, unless they are encrypted: then it keeps them in memory once they are decrypted.
	 */
	fun addStream(length: Long, isDecrypted: Boolean) = add(STREAM + if (isDecrypted) DECRYPTED + length else 0)

	/** Count [name], which PDFBox keeps once however often it reads it. */
	fun addName(name: COSName) = add(NAME + name.bytes.size)

	/**
	 * Count what PDFBox keeps for each object that the stream with [dictionary] says is packed into it, besides the
	 * objects themselves. It reads none of them when the stream does not say where the first one is.
	 */
	fun addPacked(dictionary: COSDictionary) {
		val objects = if (dictionary.containsKey(COSName.FIRST)) dictionary.getInt(COSName.N, 0) else 0
		add(PACKED * maxOf(objects, 0))
	}

	/** Count [item] as PDFBox has just read it, without the items in it, which it has read before. */
	fun add(item: COSBase?) = add(
		when (item) {
			is COSArray -> ARRAY + if (item.size() == 0) 0 else itemsOf(item)
			is COSDictionary -> DICTIONARY + ENTRY * item.size()
			is COSString -> STRING + item.bytes.size
			is COSFloat -> FLOAT
			is COSInteger -> if (item.longValue() in SHARED_INTEGERS) 0 else INTEGER
			else -> 0
		}
	)

	/**
	 * The memory for the list in [array]. A reference counts more than any other item: PDFBox makes a page, a field or
	 * an annotation of each when the list is one of those, even where it leads to nothing.
	 */
	private fun itemsOf(array: COSArray): Long =
		LIST + ITEM * array.size() + REFERENCED * array.count { it is COSObject || it is COSNull }

	private companion object {
		const val ARRAY = 80L
		const val LIST = 56L
		const val ITEM = 6L
		const val REFERENCED = 100L
		const val DICTIONARY = 216L
		const val ENTRY = 48L
		const val STRING = 48L
		const val FLOAT = 80L
		const val INTEGER = 32L
		const val READ_STREAM = 6144L
		const val PACKED = 160L

		/** What it takes for a stream, besides its dictionary. */
		const val STREAM = 150L

		/** What it takes for a stream it decrypts, besides the data. */
		const val DECRYPTED = 4096L

		/** What it takes for a name, besides its bytes. */
		const val NAME = 140L

		/** The integers PDFBox has only one object each for. */
		val SHARED_INTEGERS = -100L..256L
	}
}
