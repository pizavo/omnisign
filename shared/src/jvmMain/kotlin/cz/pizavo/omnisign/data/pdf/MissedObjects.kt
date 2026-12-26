package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSDocument
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSObjectKey

/**
 * Tells whether the file [text] holds something that belongs to its document, but that PDFBox does not show, because no
 * cross-reference that it goes by leads there.
 *
 * Every update leaves in the file what it replaces, and says so in the cross-reference it ends with. An object that is
 * not shown is therefore no loss when a cross-reference behind it tells of its number. It is one in either of these
 * cases:
 *
 * - The document knows the number, as it shows an older object with it or refers to one that is nowhere.
 * - The state that the object was written in is skipped: PDFBox does not go by the cross-reference with which it ends,
 *   and shows none of its other objects either. If it did, a later state would be made from this one, and would have
 *   left the object out. The value of a signature is lost in this way even if a later state, made from an older one,
 *   has given its number to something else.
 *
 * This looks at the places alone first, which is quick and enough for most documents. Only when it does not find one of
 * them in order are the objects read one after the other ([OuterObjects]), so that what stands inside another one does
 * not count.
 *
 * @param shown The document as PDFBox shows it.
 * @param chain The cross-references that PDFBox goes by, or none when it searched the file for the objects instead.
 * @param beside Where the parts of them are that stand apart, as the stream that a table can have beside it.
 * @param unlisted The objects that the document refers to, but that no cross-reference lists.
 * @param meter What the search counts towards that keeps something of the file besides.
 * @param packedAt The numbers of the objects in the stream of objects that begins at a place.
 */
internal class MissedObjects(
	private val text: PdfText,
	private val shown: COSDocument,
	private val chain: List<CrossReference>,
	beside: Collection<Long>,
	private val unlisted: UnlistedObjects,
	private val meter: ObjectMeter,
	private val packedAt: (ObjectBeginning) -> Set<Long>,
) {
	private val work = DocumentWork.current()
	private val inChain = chain.mapTo(mutableSetOf()) { it.place } + beside.map { text.skipBlanks(it.toInt()) }

	/** Where each object that PDFBox shows is, by its number, or where the stream is that it is packed into. */
	private val places: Map<Long, Int> by lazy {
		unlisted.found.forEach { shown.getObjectFromPool(it).`object` }
		val places = mutableMapOf<Long, Int>()
		shown.xrefTable.forEach { (key, place) ->
			val holder = if (place < 0) shown.xrefTable[COSObjectKey(-place, 0)] ?: 0 else place
			places.merge(key.number, text.skipBlanks(holder.toInt()), ::maxOf)
		}
		places
	}

	/** The numbers that the document lists or refers to. */
	private val known: Set<Long> by lazy { places.keys + unlisted.missing.map { it.number } }

	/** Whether there is anything that is missed. */
	fun any(): Boolean = hasSuspects() && isMissed()

	/** Whether something that reads like an object is not where the cross-references say, wherever it stands. */
	private fun hasSuspects(): Boolean {
		var hidden = false
		for (place in 0 until text.size) {
			when (text[place]) {
				'o' -> text.objectAt(place)?.let {
					work?.step()
					hidden = !isShown(it)
					if (hidden && !isReplaced(it.number, it.place)) return true
				}
				'/' -> if (hidden && MARKS.any { text.hasWhole(it, place) }) return true
			}
		}
		return false
	}

	/**
	 * Whether one of the objects that stand in the file by themselves is missed.
	 *
	 * PDFBox searches the file for an object that it does not know and lists it from then on, as it does for the length
	 * of a stream in a skipped state. So only the numbers that were known before that count as shown.
	 */
	private fun isMissed(): Boolean {
		var isStateMissed = false
		var isStateUsed = false
		for (outer in OuterObjects(text, meter, ::numberIn)) {
			val beginning = outer.beginning
			if (outer.isCrossReference || outer.place in inChain) {
				if (isStateMissed && !isStateUsed && outer.place !in inChain) return true
				isStateMissed = false
				isStateUsed = false
			} else if (beginning != null && beginning.number in known && isShown(beginning)) {
				isStateUsed = true
			} else if (beginning != null) {
				val packed = if (outer.holdsObjects) packedAt(beginning) else emptySet()
				val missed = packed.ifEmpty { setOf(beginning.number) }.filterNot { isReplaced(it, outer.place) }
				if (missed.any { it in known }) return true
				if (missed.isNotEmpty() || outer.isSignature && isSkippable(outer.place)) isStateMissed = true
			}
		}
		return false
	}

	/** Whether PDFBox shows the object with this [beginning], or goes by the cross-reference that it is. */
	private fun isShown(beginning: ObjectBeginning): Boolean =
		shown.xrefTable[COSObjectKey(beginning.number, beginning.generation)]?.toInt() == beginning.place ||
			beginning.place in inChain || places[beginning.number] == beginning.place

	/** Whether another object has taken the [number] of the one at [place] since, or it has been given up. */
	private fun isReplaced(number: Long, place: Int): Boolean =
		chain.any { it.place > place && it.tellsOf(number) } || places.getOrDefault(number, 0) > place

	/**
	 * Whether a state of the document that ends behind [place] would be one of those that later ones build on. None is
	 * when the document was written anew since, and nothing tells when PDFBox searched the file for the objects.
	 */
	private fun isSkippable(place: Int): Boolean = chain.isNotEmpty() && chain.none { it.place > place && it.isWhole }

	/** What the object with [number] is, if it is a number itself. */
	private fun numberIn(number: Long): Long? =
		(shown.getObjectFromPool(COSObjectKey(number, 0)).`object` as? COSNumber)?.longValue()

	private companion object {
		/** What makes an object count that another has replaced: the value of a signature, and a stream of objects. */
		val MARKS = listOf("/ByteRange", "/ObjStm")
	}
}
