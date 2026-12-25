package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject

/**
 * Tells two states of the document with this [catalog] apart by what it carries (see [CarriedPart]).
 *
 * An attachment counts with its name, all that the document says of it and its data, and a script with its name and
 * all that it does. The order they stand in does not count, nor how the tree of names is built, as a program may write
 * that anew. The files that belong to a page or to something on it are compared with the page (see [PageFingerprints]).
 *
 * @throws java.io.IOException When a stream cannot be read.
 */
internal class CarriedParts(private val catalog: COSDictionary) {

	private val fingerprints = Fingerprints { true }
	private val parts: Map<CarriedPart, List<List<String>>> =
		UnpackingBudget.current?.countAlone(::readParts) ?: readParts(ObjectMeter(Long.MAX_VALUE))

	/** The parts that are not the same in [other] as here. */
	fun changedIn(other: CarriedParts): Set<CarriedPart> =
		CarriedPart.entries.filter { parts[it] != other.parts[it] }.toSet()

	/** Read all parts, which count in [meter]. */
	private fun readParts(meter: ObjectMeter): Map<CarriedPart, List<List<String>>> = mapOf(
		CarriedPart.ATTACHMENTS to
			listOf(named(COSName.EMBEDDED_FILES, meter), listed(catalog.getDictionaryObject(COSName.AF), meter)),
		CarriedPart.SCRIPTS to listOf(named(COSName.JAVA_SCRIPT, meter)),
	)

	/** The fingerprints of all that the document has a name for in its tree of names of this [kind]. */
	private fun named(kind: COSName, meter: ObjectMeter): List<String> = buildList {
		NameTree(catalog.getCOSDictionary(COSName.NAMES)?.getCOSDictionary(kind)).forEach(meter) { name, value ->
			meter.add(FINGERPRINT)
			add(fingerprints.of(name) + fingerprints.ofResource(value.resolved()))
		}
	}.sorted()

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
	}
}
