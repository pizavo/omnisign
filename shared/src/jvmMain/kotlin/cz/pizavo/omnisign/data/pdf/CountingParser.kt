package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSDocument
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.io.RandomAccessReadBuffer
import org.apache.pdfbox.pdfparser.PDFObjectStreamParser
import org.apache.pdfbox.pdfparser.PDFParser
import org.apache.pdfbox.pdfparser.XrefTrailerResolver

/**
 * Reads [pdf] once as PDFBox reads it, to tell [meter] of everything PDFBox would keep in memory, and of what is
 * [KeptByDss] besides.
 *
 * A document can make PDFBox keep far more than the document is long: entries of its cross-reference table that take
 * no bytes, objects whose text overlaps, small objects that PDFBox needs many times their text for. PDFBox has no
 * limit for any of it, but it calls a method that can be overridden for each object it reads. This reads the table as
 * PDFBox does when it opens a document, then every object that the table or a reference names, and drops each.
 *
 * What this parser cannot read, PDFBox cannot read either when it opens the document, and says so then. Objects that
 * are nested so deep that the stack overflows are an error here too, as the rest of them would not be counted.
 */
internal class CountingParser(pdf: ByteArray, private val meter: ObjectMeter) : PDFParser(Source(pdf), null) {

	private val names = mutableSetOf<COSName>()
	private val objectStreams = mutableSetOf<Long>()
	private val unlisted = mutableSetOf<COSObjectKey>()
	private val unread = ArrayDeque<COSObjectKey>()
	private val keptByDss = KeptByDss(meter)

	/** Whether all objects have been counted, so that one which is read again for what DSS makes of it is not. */
	private var isAllCounted = false

	init {
		document = Document()
		xrefTrailerResolver = Tables()
	}

	/**
	 * Read the whole document.
	 *
	 * @throws ObjectsTooLargeException When [meter] has enough.
	 */
	fun count() {
		(attempt { parse() } ?: return).use {
			document.xrefTable.entries.map { it.key to it.value }.forEach { (key, place) ->
				if (place < 0) countObjectStream(-place) else read(key)
			}
			while (unread.isNotEmpty()) read(unread.removeFirst())
			isAllCounted = true
			keptByDss.sources.forEach { attempt { keptByDss.count(it) } }
		}
	}

	/** Read the object with [key]. */
	private fun read(key: COSObjectKey) {
		attempt { parseObjectDynamically(key, false) }
	}

	/** Read the objects in the stream with [number], unless that has been done. */
	private fun countObjectStream(number: Long) {
		if (!objectStreams.add(number)) return
		attempt {
			(document.getObjectFromPool(getObjectKey(number, 0)).`object` as? COSStream)?.let { ObjectStream(it) }
				?.parseAllObjects()
		}
	}

	/** What [block] returns, or `null` when it cannot read what it is meant to. */
	private fun <T> attempt(block: () -> T): T? = try {
		block()
	} catch (e: ObjectsTooLargeException) {
		throw e
	} catch (_: Exception) {
		null
	}

	override fun parseDirObject(): COSBase? = super.parseDirObject().also(::count)

	override fun parseCOSName(): COSName? = super.parseCOSName().also(::countName)

	/** Count [item], which has just been read. */
	private fun count(item: COSBase?) {
		if (isAllCounted) return
		meter.add(item)
		keptByDss.note(item)
	}

	/** Count [name] if it is new, as PDFBox keeps each name once. */
	private fun countName(name: COSName?) {
		if (name != null && names.add(name)) meter.add(NAME + name.bytes.size)
	}

	/** The object with [key] from the stream with [number], for PDFBox to go on with while it opens the document. */
	override fun parseObjectStreamObject(number: Long, key: COSObjectKey): COSBase? {
		countObjectStream(number)
		return super.parseObjectStreamObject(number, key)
	}

	/** The document that [CountingParser] reads, which counts what PDFBox keeps apart from the objects themselves. */
	private inner class Document : COSDocument(null, this@CountingParser) {

		override fun addXRefTable(table: Map<COSObjectKey, Long>) {
			meter.add(LISTED * table.size)
			super.addXRefTable(table)
		}

		override fun getObjectFromPool(key: COSObjectKey?): COSObject? {
			if (key != null && key !in xrefTable && unlisted.add(key)) {
				meter.add(UNLISTED)
				unread.add(key)
			}
			return super.getObjectFromPool(key)
		}

		override fun createCOSStream(dictionary: COSDictionary, start: Long, length: Long): COSStream {
			val objects = if (dictionary.containsKey(COSName.FIRST)) dictionary.getInt(COSName.N, 0) else 0
			val decrypted = if (securityHandler == null) 0 else length + DECRYPTED
			meter.add(STREAM + PACKED * maxOf(objects, 0) + decrypted)
			return super.createCOSStream(dictionary, start, length)
		}
	}

	/** The cross-reference tables of the document, which count every entry before it is kept. */
	private inner class Tables : XrefTrailerResolver() {

		override fun setXRef(key: COSObjectKey, place: Long) {
			meter.add(ENTRY)
			super.setXRef(key, place)
		}
	}

	/**
	 * Reads the objects in [stream]. It looks no number up in the table of the document, which PDFBox would go through
	 * once for every such stream.
	 */
	private inner class ObjectStream(stream: COSStream) : PDFObjectStreamParser(stream, References()) {

		override fun parseDirObject(): COSBase? = super.parseDirObject().also(::count)

		override fun parseCOSName(): COSName? = super.parseCOSName().also(::countName)
	}

	/** Stands for the document in an [ObjectStream], with the references of the document and without its table. */
	private inner class References : COSDocument() {

		override fun getObjectFromPool(key: COSObjectKey?): COSObject? =
			this@CountingParser.document.getObjectFromPool(key)
	}

	/**
	 * The bytes of the document. They ask for the computing time too, as PDFBox can read the same ones over and over
	 * without coming to an object.
	 */
	private class Source(pdf: ByteArray) : RandomAccessReadBuffer(pdf) {

		private val work = DocumentWork.current()
		private var reads = 0

		override fun read(): Int {
			count()
			return super.read()
		}

		override fun read(target: ByteArray, offset: Int, length: Int): Int {
			count()
			return super.read(target, offset, length)
		}

		/** Ask for the time once in a while. */
		private fun count() {
			if (++reads % READS_PER_CHECK == 0) work?.check()
		}
	}

	private companion object {
		/** What PDFBox takes for an entry while it reads the table it is in. */
		const val ENTRY = 90L

		/** What it takes for each object that all tables together name, once they are read. */
		const val LISTED = 240L

		/** What it takes for a reference to an object that no table names. */
		const val UNLISTED = 130L

		/** What it takes for each object in a stream, besides the object. */
		const val PACKED = 160L

		/** What it takes for a stream, besides its dictionary. */
		const val STREAM = 150L

		/** What it takes for a stream it decrypts, besides the data. */
		const val DECRYPTED = 4096L

		/** What it takes for a name, besides its bytes. */
		const val NAME = 140L

		const val READS_PER_CHECK = 4096
	}
}
