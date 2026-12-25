package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import java.util.IdentityHashMap

/**
 * The places in a document that its [catalog] has a name for, by which a link can lead there: in the tree of names of
 * later versions of PDF, and in the dictionary of the first ones.
 */
internal class NamedPlaces(private val catalog: COSDictionary) {

	private val places by lazy {
		UnpackingBudget.current?.countAlone(::readPlaces) ?: readPlaces(ObjectMeter(Long.MAX_VALUE))
	}

	/**
	 * All that the document has under [name], a string or a name, as programs differ in which one they take when there
	 * are several. What is neither stands for no place.
	 */
	fun under(name: COSBase?): List<COSBase?> = name.key()?.let { places[it] }.orEmpty()

	/** Read all places. Each counts in [meter], as many parts of the tree can share one list of them. */
	private fun readPlaces(meter: ObjectMeter): Map<String, List<COSBase?>> {
		val found = mutableMapOf<String, MutableList<COSBase?>>()

		/** Keep [place] under [name]. */
		fun keep(name: COSBase?, place: COSBase?) {
			val key = name.key() ?: return
			meter.add(PLACE + key.length)
			found.getOrPut(key) { ArrayList(1) } += place
		}

		catalog.getCOSDictionary(COSName.DESTS)?.entrySet()?.sortedBy { it.key }?.forEach { keep(it.key, it.value) }
		val parts = ArrayDeque(listOfNotNull(catalog.getCOSDictionary(COSName.NAMES)?.getCOSDictionary(COSName.DESTS)))
		val seen = IdentityHashMap<COSDictionary, Unit>()
		while (parts.isNotEmpty()) {
			val part = parts.removeFirst()
			if (seen.put(part, Unit) != null) continue
			part.getCOSArray(COSName.NAMES)?.let { names ->
				for (index in 1 until names.size() step 2) keep(names.getObject(index - 1), names.get(index))
			}
			part.getCOSArray(COSName.KIDS)?.let { kids ->
				for (index in 0 until kids.size()) {
					meter.add(PLACE)
					(kids.getObject(index) as? COSDictionary)?.let(parts::add)
				}
			}
		}
		return found
	}

	/** The bytes of this name or string, or `null` if it is something else. */
	private fun COSBase?.key(): String? = when (this) {
		is COSString -> bytes.toString(Charsets.ISO_8859_1)
		is COSName -> bytes.toString(Charsets.ISO_8859_1)
		else -> null
	}

	private companion object {
		/** What a place takes here besides its name. */
		const val PLACE = 192L
	}
}
