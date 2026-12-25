package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import java.util.IdentityHashMap

/**
 * What a document has under the names in the tree that begins with [root]. A document keeps the places of its links in
 * such a tree, its attachments and its scripts.
 */
internal class NameTree(private val root: COSDictionary?) {

	/**
	 * Hand each name and what it stands for to [action], the latter as a reference if it is one. Each counts in [meter],
	 * as many parts of the tree can share one list of them.
	 */
	fun forEach(meter: ObjectMeter, action: (name: COSBase?, value: COSBase?) -> Unit) {
		val parts = ArrayDeque(listOfNotNull(root))
		val seen = IdentityHashMap<COSDictionary, Unit>()
		while (parts.isNotEmpty()) {
			val part = parts.removeFirst()
			if (seen.put(part, Unit) != null) continue
			part.getCOSArray(COSName.NAMES)?.let { names ->
				for (index in 1 until names.size() step 2) {
					meter.add(ITEM)
					action(names.getObject(index - 1), names.get(index))
				}
			}
			part.getCOSArray(COSName.KIDS)?.let { kids ->
				for (index in 0 until kids.size()) {
					meter.add(ITEM)
					(kids.getObject(index) as? COSDictionary)?.let(parts::add)
				}
			}
		}
	}

	private companion object {
		/** What a name takes in a list of all of them, or a part of the tree among those still to be read. */
		const val ITEM = 192L
	}
}
