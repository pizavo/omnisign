package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import java.util.Arrays
import java.util.IdentityHashMap

/**
 * What a document has under the names in the tree that begins with [root]. A document keeps the places of its links in
 * such a tree, its attachments and its scripts.
 */
internal class NameTree(private val root: COSDictionary?) {

	/**
	 * Hand each name and what it stands for to [action], the latter as a reference if it is one, and whether a program
	 * that looks for the name comes to it. Such a program goes by the first and the last name that each part of the
	 * tree gives for itself, and passes over a part if the name is not between them. Each name counts in [meter], as
	 * many parts of the tree can share one list of them.
	 */
	fun forEach(meter: ObjectMeter, action: (name: COSBase?, value: COSBase?, isReached: Boolean) -> Unit) {
		val parts = ArrayDeque(listOfNotNull(root?.let { Part(it, first = null, last = null) }))
		val seen = IdentityHashMap<COSDictionary, Unit>()
		while (parts.isNotEmpty()) {
			val part = parts.removeFirst()
			if (seen.put(part.dictionary, Unit) != null) continue
			part.dictionary.getCOSArray(COSName.NAMES)?.let { names ->
				for (index in 1 until names.size() step 2) {
					meter.add(ITEM)
					val name = names.getObject(index - 1)
					action(name, names.get(index), part.covers(name))
				}
			}
			part.dictionary.getCOSArray(COSName.KIDS)?.let { kids ->
				for (index in 0 until kids.size()) {
					meter.add(ITEM)
					(kids.getObject(index) as? COSDictionary)?.let { parts += part.above(it) }
				}
			}
		}
	}

	/** A part of the tree, in which a program looks for the names from [first] to [last], if these are given. */
	private class Part(val dictionary: COSDictionary, private val first: ByteArray?, private val last: ByteArray?) {

		/** The part [kid] of this one, in which a program looks for no more names than in this one. */
		fun above(kid: COSDictionary): Part {
			val limits = kid.getCOSArray(COSName.LIMITS)
			val (from, to) = listOf(0, 1).map { index ->
				(limits?.takeIf { it.size() > index }?.getObject(index) as? COSString)?.bytes
			}
			return Part(
				kid,
				listOfNotNull(first, from).maxWithOrNull(Arrays::compareUnsigned),
				listOfNotNull(last, to).minWithOrNull(Arrays::compareUnsigned),
			)
		}

		/** Whether a program that looks for [name] looks in this part. */
		fun covers(name: COSBase?): Boolean {
			val bytes = (name as? COSString)?.bytes ?: return true
			return (first == null || Arrays.compareUnsigned(first, bytes) <= 0) &&
				(last == null || Arrays.compareUnsigned(bytes, last) <= 0)
		}
	}

	private companion object {
		/** What a name takes in a list of all of them, or a part of the tree among those still to be read. */
		const val ITEM = 192L
	}
}
