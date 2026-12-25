package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSDocument
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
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
internal class CountingParser(pdf: ByteArray, private val meter: ObjectMeter) :
	PDFParser(WorkCheckingBytes(pdf), null) {

	private val names = mutableSetOf<COSName>()
	private val objectStreams = mutableMapOf<Long, Packed>()
	private val unlisted = mutableSetOf<COSObjectKey>()
	private val unread = ArrayDeque<COSObjectKey>()
	private val keptByDss = KeptByDss(meter)

	/** The objects that the cross-reference of the document lists, to some of which there are references before it. */
	private var listed = emptySet<COSObjectKey>()

	private val found = objectsIn(pdf)

	/** Whether all objects have been counted, so that one which is read again for what DSS makes of it is not. */
	private var isAllCounted = false

	init {
		document = Document()
		xrefTrailerResolver = Tables()
	}

	/**
	 * Read the whole document.
	 *
	 * @return The objects that the document refers to and has, but that no cross-reference lists, of which there are
	 *   none in a sound one. PDFBox finds those that are not packed by searching the file for them.
	 * @throws ObjectsTooLargeException When [meter] has enough.
	 */
	fun count(): Set<COSObjectKey> {
		meter.add(ENTRY * found)
		val hidden = mutableSetOf<COSObjectKey>()
		(attempt { parse() } ?: return emptySet()).use {
			document.xrefTable.entries.map { it.key to it.value }.forEach { (key, place) ->
				if (place < 0) countPacked(-place, key) else read(key)
			}
			while (unread.isNotEmpty()) unread.removeFirst().let { if (read(it)) hidden += it }
			isAllCounted = true
			keptByDss.sources.forEach { attempt { keptByDss.count(it) } }
		}
		objectStreams.values.forEach { packed -> packed.keys.filterTo(hidden) { it in unlisted } }
		return hidden - listed
	}

	/**
	 * How many objects PDFBox finds when it searches all of [pdf] for them, which one reference that leads nowhere is
	 * enough for. It keeps the place of each then.
	 */
	private fun objectsIn(pdf: ByteArray): Int {
		var count = 0
		for (place in 1..pdf.size - MARK.size) {
			if (isWhitespace(pdf[place - 1].toInt()) && MARK.indices.all { pdf[place + it] == MARK[it] }) count++
		}
		return count
	}

	/** Read the object with [key], and tell whether there is one. */
	private fun read(key: COSObjectKey): Boolean =
		attempt { parseObjectDynamically(key, false) }.let { it != null && it != COSNull.NULL }

	/**
	 * Count the objects in the stream with [number], where the object with [key] is meant to be. If it is not, all of
	 * them count once more: PDFBox reads the stream again then, and keeps what is in it beside what it took out before.
	 * It does so for each object that is missing, but keeps no more than that.
	 */
	private fun countPacked(number: Long, key: COSObjectKey) {
		val packed = objectStreams[number] ?: Packed().also {
			objectStreams[number] = it
			attempt { countAll(number, it) }
		}
		if (key in packed.keys) return
		meter.add(packed.size)
		packed.size = 0
	}

	/** Read all objects in the stream with [number], which [packed] stands for. */
	private fun countAll(number: Long, packed: Packed) {
		val stream = document.getObjectFromPool(getObjectKey(number, 0)).`object` as? COSStream ?: return
		val before = meter.counted
		val objects = ObjectStream(stream)
		val read = objects.parseAllObjects().filterValues { it != null }
		if (!objects.hasDoubles) packed.keys += read.keys
		packed.size = meter.counted - before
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
		countPacked(number, key)
		return super.parseObjectStreamObject(number, key)
	}

	/** The document that [CountingParser] reads, which counts what PDFBox keeps apart from the objects themselves. */
	private inner class Document : COSDocument(null, this@CountingParser) {

		override fun addXRefTable(table: Map<COSObjectKey, Long>) {
			meter.add(LISTED * table.size)
			super.addXRefTable(table)
			listed = table.keys.toSet()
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

	/** What is known of a stream of objects: the [keys] of those PDFBox finds in it, and what all of them count for. */
	private class Packed {
		val keys = mutableSetOf<COSObjectKey>()
		var size = 0L
	}

	/**
	 * Reads the objects in [stream]. It looks no number up in the table of the document, which PDFBox would go through
	 * once for every such stream.
	 */
	private inner class ObjectStream(stream: COSStream) : PDFObjectStreamParser(stream, References()) {

		private val numbers = mutableSetOf<Long>()

		/** Whether two objects have the same number. It takes the table to know which of them PDFBox finds, if any. */
		var hasDoubles = false
			private set

		override fun readObjectNumber(): Long =
			super.readObjectNumber().also { if (!numbers.add(it)) hasDoubles = true }

		override fun parseDirObject(): COSBase? = super.parseDirObject().also(::count)

		override fun parseCOSName(): COSName? = super.parseCOSName().also(::countName)
	}

	/** Stands for the document in an [ObjectStream], with the references of the document and without its table. */
	private inner class References : COSDocument() {

		override fun getObjectFromPool(key: COSObjectKey?): COSObject? =
			this@CountingParser.document.getObjectFromPool(key)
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

		/** What stands in front of an object, behind its number and a space. */
		val MARK = "obj".encodeToByteArray()
	}
}
