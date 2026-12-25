package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import java.util.IdentityHashMap

/**
 * The fields of [form] as the form lists them: each names its parts, which are other fields or the annotations that
 * show it. Some programs find what a field has that way. Others, and PDFBox where it starts from an annotation, go
 * from each part to the field that it says is above it ([FormField]), and a document need not say the same in both.
 */
internal class FieldTree(private val form: COSDictionary?) {

	private val listing by lazy {
		UnpackingBudget.current?.countAlone(::readListing) ?: readListing(ObjectMeter(Long.MAX_VALUE))
	}

	/** All that the form lists, and all that one of these lists, each once and in no order. */
	val all: Set<COSDictionary> get() = listing.all

	/**
	 * The fields that list [part], and those that list one of these, each once and the nearest first. Each counts
	 * towards the computing time of the document, as there can be many above each of many annotations.
	 */
	fun above(part: COSDictionary): List<COSDictionary> {
		val work = DocumentWork.current()
		val found = LinkedHashSet<COSDictionary>()
		val next = ArrayDeque(listOf(part))
		while (next.isNotEmpty()) {
			listing.above[next.removeFirst()].orEmpty().forEach { field ->
				work?.step()
				if (found.add(field)) next += field
			}
		}
		return found.toList()
	}

	/**
	 * Read which fields list each part. Every item of a list counts in [meter], as many fields can share one list.
	 */
	private fun readListing(meter: ObjectMeter): Listing {
		val found = IdentityHashMap<COSDictionary, MutableList<COSDictionary>>()
		val next = ArrayDeque(form?.partsUnder(COSName.FIELDS, meter).orEmpty())
		val seen = IdentityHashMap<COSDictionary, Unit>()
		while (next.isNotEmpty()) {
			val field = next.removeFirst()
			if (seen.put(field, Unit) != null) continue
			field.partsUnder(COSName.KIDS, meter).forEach { part ->
				found.getOrPut(part) { ArrayList(1) } += field
				next += part
			}
		}
		return Listing(found, seen.keys)
	}

	/** The dictionaries in the list that this has under [key]. All that is in the list counts in [meter]. */
	private fun COSDictionary.partsUnder(key: COSName, meter: ObjectMeter): List<COSDictionary> {
		val list = getCOSArray(key) ?: return emptyList()
		return (0 until list.size()).mapNotNull { index ->
			meter.add(ITEM)
			list.getObject(index) as? COSDictionary
		}
	}

	/** What is there: [all] of it, and for each what is right [above] it. */
	private class Listing(val above: Map<COSDictionary, List<COSDictionary>>, val all: Set<COSDictionary>)

	private companion object {
		/** What an item of a list takes here. */
		const val ITEM = 128L
	}
}
