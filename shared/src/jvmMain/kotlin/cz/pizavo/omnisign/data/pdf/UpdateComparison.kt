package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSDocument
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString

/**
 * Tells whether [after], which an operation made by adding an update to the file of [before], still has all of that
 * document.
 *
 * It does when everything can be reached as before: whoever follows a reference comes to the same object in both. An
 * update leaves nearly every object where it is, and those are not even read. The few it writes anew, as the catalog,
 * the form and a page, have to have all that they had, and may have more. So nothing is missing in the end, whatever
 * may have been wrong with the document: no page, no attachment, no earlier signature and none of its bytes.
 *
 * What no program can show does not count, as PDFBox drops some of it: an item of an array that is empty or refers to
 * an object that does not exist, wherever it stands, an annotation that is no dictionary, and annotations or fields
 * that are no array.
 *
 * @param unlisted The objects that [before] refers to and has, but that no cross-reference of it lists
 *   ([CountingParser.count]).
 */
internal class UpdateComparison(
	private val before: COSDocument,
	private val after: COSDocument,
	private val unlisted: Set<COSObjectKey>,
) {

	private val compared = mutableSetOf<Pair<COSBase, COSBase>>()

	/** The object that the extensions to the PDF version are, if the catalog refers to one. DSS changes it in place. */
	private val extensions =
		(before.trailer.getCOSDictionary(COSName.ROOT)?.getItem(EXTENSIONS) as? COSObject)?.key

	/** Whether [after] has all of [before]. */
	fun keepsAll(): Boolean {
		val work = DocumentWork.current()
		return before.isEncrypted == after.isEncrypted &&
			listOf(COSName.ROOT, COSName.INFO)
				.all { isKept(before.trailer.getItem(it), after.trailer.getItem(it)) } &&
			(before.xrefTable.keys + unlisted).all {
				work?.step()
				it == extensions || isKept(it)
			}
	}

	/**
	 * Whether the object with [key] is where it was, or has all that it had. PDFBox does not find every [unlisted] one,
	 * but no other may take its number either.
	 */
	private fun isKept(key: COSObjectKey): Boolean {
		val place = before.placeOf(key)
		return place == after.placeOf(key) || place != null &&
			isKept(before.getObjectFromPool(key).`object`, after.getObjectFromPool(key).`object`)
	}

	/**
	 * Where this document has the object with [key], or in which stream of objects, or `null` if it has none. PDFBox
	 * searches the file for one that no cross-reference lists as soon as it is asked for it, and notes the place.
	 */
	private fun COSDocument.placeOf(key: COSObjectKey): Long? = xrefTable[key] ?: run {
		getObjectFromPool(key).`object`
		xrefTable[key]
	}

	/** Whether [new] has all that [old] has, which is what an object or an entry held before. */
	private fun isKept(old: COSBase?, new: COSBase?): Boolean {
		if (old.isSameReferenceAs(new)) return true
		val was = old.resolved()
		val now = new.resolved()
		return when {
			was == null || was == COSNull.NULL -> true
			now == null -> false
			!compared.add(was to now) -> true
			was is COSStream -> now is COSStream && was.data().contentEquals(now.data()) && hasEntriesOf(was, now)
			was is COSDictionary -> now is COSDictionary && now !is COSStream && hasEntriesOf(was, now)
			was is COSArray -> now is COSArray && hasItemsOf(was, now) { it != null && it != COSNull.NULL }
			was is COSString -> now is COSString && was.bytes.contentEquals(now.bytes)
			was is COSNumber -> now is COSNumber && was.floatValue() == now.floatValue()
			else -> was == now
		}
	}

	/** Whether [new] has all entries of [old], apart from those that an update sets anew. */
	private fun hasEntriesOf(old: COSDictionary, new: COSDictionary): Boolean = old.entrySet().all { (name, value) ->
		when (name) {
			in SET_ANEW -> true
			COSName.ANNOTS -> hasItemsOf(value.resolved(), new.getItem(name).resolved()) { it is COSDictionary }
			COSName.FIELDS -> value.resolved() !is COSArray || isKept(value, new.getItem(name))
			else -> isKept(value, new.getItem(name))
		}
	}

	/**
	 * Whether the array [new] has all items of the array [old] that [counts] says are worth something, in the same
	 * order and with no other in front of them or in between. It does if [old] is no array.
	 */
	private fun hasItemsOf(old: COSBase?, new: COSBase?, counts: (COSBase?) -> Boolean): Boolean {
		if (old !is COSArray) return true
		val items = (new as? COSArray)?.toList().orEmpty()
		var next = 0
		return old.all { was ->
			while (next < items.size && !was.isSameReferenceAs(items[next]) && !counts(items[next].resolved())) next++
			val now = items.getOrNull(next)
			when {
				was.isSameReferenceAs(now) -> true.also { next++ }
				!counts(was.resolved()) -> true
				else -> isKept(was, now).also { next++ }
			}
		}
	}

	/** Whether this and [other] refer to the object with the same number. */
	private fun COSBase?.isSameReferenceAs(other: COSBase?): Boolean =
		this is COSObject && other is COSObject && key == other.key

	/** What this refers to, or this if it is no reference. */
	private fun COSBase?.resolved(): COSBase? = if (this is COSObject) `object` else this

	/** What this stream holds, as it is packed. */
	private fun COSStream.data(): ByteArray = createRawInputStream().use { it.readBytes() }

	private companion object {
		val EXTENSIONS: COSName = COSName.getPDFName("Extensions")

		/**
		 * What DSS and PDFBox set anew when they sign or extend a document: the validation data and the extensions
		 * to the PDF version in the catalog, and in the form the flags that say it is signed and the resources of
		 * the signatures that can be seen.
		 */
		val SET_ANEW = setOf("DSS", "SigFlags", "DR").map(COSName::getPDFName).toSet() + EXTENSIONS
	}
}
