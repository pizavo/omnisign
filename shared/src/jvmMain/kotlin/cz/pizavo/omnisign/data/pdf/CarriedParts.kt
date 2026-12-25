package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Tells two states of the document with this [catalog] apart by what it carries (see [CarriedPart]).
 *
 * An attachment counts with its name, all that the document says of it and its data, and a script with its name and
 * all that it does. The order they stand in does not count, nor how the tree of names is built, as a program may write
 * that anew.
 *
 * So do the files and the actions of the annotations and the form fields. [PageFingerprints] tells when something that
 * was there has changed, but what was added on top of a page after signing does not count there.
 *
 * @param holders The pages and the parts of the page tree above them, in which a program may find annotations.
 * @throws java.io.IOException When a stream cannot be read.
 */
internal class CarriedParts(
	private val catalog: COSDictionary,
	private val holders: Sequence<COSDictionary> = emptySequence(),
) {

	private val fingerprints = Fingerprints { true }
	private val parts: Map<CarriedPart, List<Any>> =
		UnpackingBudget.current?.countAlone(::readParts) ?: readParts(ObjectMeter(Long.MAX_VALUE))

	/** The parts that are not the same in [other] as here. */
	fun changedIn(other: CarriedParts): Set<CarriedPart> =
		CarriedPart.entries.filter { parts[it] != other.parts[it] }.toSet()

	/** Read all parts, which count in [meter]. */
	private fun readParts(meter: ObjectMeter): Map<CarriedPart, List<Any>> {
		val used = annotations(meter).apply { addAll(FieldTree(catalog.getCOSDictionary(COSName.ACRO_FORM)).all) }
		return mapOf(
			CarriedPart.ATTACHMENTS to listOf(
				named(COSName.EMBEDDED_FILES, meter), listed(catalog.getDictionaryObject(COSName.AF), meter),
				used.with(meter) { FILES },
			),
			CarriedPart.SCRIPTS to listOf(
				named(COSName.JAVA_SCRIPT, meter), setOf(catalog).with(meter) { ON_OPENING },
				used.with(meter) { if (it.leadsOnly()) ON_EVENTS else ACTIONS },
			),
		)
	}

	/**
	 * The fingerprints of all that the document has a name for in its tree of names of this [kind], each with that of
	 * the name. What has the same name stays in its order, as programs differ in which one they take.
	 */
	private fun named(kind: COSName, meter: ObjectMeter): List<Pair<String, String>> = buildList {
		NameTree(catalog.getCOSDictionary(COSName.NAMES)?.getCOSDictionary(kind))
			.forEach(meter) { name, value, isReached ->
				meter.add(FINGERPRINT)
				val found = fingerprints.ofResource(value.resolved())
				add(fingerprints.of(name) to if (isReached) found else "not reached: $found")
			}
	}.sortedBy { it.first }

	/** The annotations in all [holders], each once, as pages can share a list of them. */
	private fun annotations(meter: ObjectMeter): MutableSet<COSDictionary> {
		val found = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
		val read = Collections.newSetFromMap(IdentityHashMap<COSArray, Boolean>())
		holders.forEach { holder ->
			DocumentWork.current()?.step()
			holder.getCOSArray(COSName.ANNOTS)?.takeIf(read::add)?.let { list ->
				for (index in 0 until list.size()) {
					meter.add(ANNOTATION)
					(list.getObject(index) as? COSDictionary)?.let(found::add)
				}
			}
		}
		return found
	}

	/** The fingerprints of what each of these has under those of its [keys] that it has, if any. */
	private fun Set<COSDictionary>.with(meter: ObjectMeter, keys: (COSDictionary) -> List<COSName>): List<String> =
		mapNotNull { part ->
			DocumentWork.current()?.step()
			keys(part).filter(part::containsKey).takeIf { it.isNotEmpty() }?.let { present ->
				meter.add(FINGERPRINT)
				fingerprints.ofPart(COSDictionary().apply { present.forEach { setItem(it, part.getItem(it)) } })
			}
		}.sorted()

	/** Whether a click on this does no more than lead somewhere, as a link does. */
	private fun COSDictionary.leadsOnly(): Boolean = getCOSDictionary(COSName.A).let {
		it == null || !it.containsKey(COSName.NEXT) && it.getDictionaryObject(COSName.S) in LEADS
	}

	/** The fingerprints of the [files] that belong to the document as a whole, which are a list. */
	private fun listed(files: COSBase?, meter: ObjectMeter): List<String> =
		if (files !is COSArray) listOf(fingerprints.ofResource(files)) else (0 until files.size()).map { index ->
			meter.add(FINGERPRINT)
			fingerprints.ofResource(files.getObject(index))
		}.sorted()

	/** What this refers to, if it is a reference, or else itself. */
	private fun COSBase?.resolved(): COSBase? = if (this is COSObject) getObject() else this

	private companion object {
		/** What the fingerprints of one name and of what it stands for take. */
		const val FINGERPRINT = 256L

		/** What an annotation takes in a set of all of them. */
		const val ANNOTATION = 64L

		/** Where an annotation has the file that it shows, and any part of a document the files that belong to it. */
		val FILES = listOf(COSName.FS, COSName.AF)

		/** What a program does when it opens the document, and when somebody prints, saves or closes it. */
		val ON_OPENING = listOf(COSName.OPEN_ACTION, COSName.AA)

		/** What an annotation or a field does when something happens to it, such as when its page is opened. */
		val ON_EVENTS = listOf(COSName.AA)

		/** [ON_EVENTS], and what it does when somebody clicks on it. */
		val ACTIONS = listOf(COSName.A, COSName.AA)

		/** The actions that lead to another place, in this document or in another one. */
		val LEADS = listOf("GoTo", "GoToR", "URI", "Named").map(COSName::getPDFName)
	}
}
