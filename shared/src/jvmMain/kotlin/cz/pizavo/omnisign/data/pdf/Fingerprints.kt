package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.IdentityHashMap

/**
 * Tells the objects of one state of a document apart by all they hold and refer to, without reading any of it as a
 * font, a picture or anything else. Streams are taken as they are in the document, packed.
 *
 * What was read of a stream, and of a resource such as a font, is kept, since the pages of a document share them. The
 * objects of another state of the document are others, so they need [Fingerprints] of their own.
 *
 * Whatever is added and whatever is read of a stream counts towards the computing time of the document, as many
 * annotations can share one look that takes long to go through.
 *
 * @param isEnabled Whether the document shows the contents of a layer. A layer that is switched on or off has another
 *   fingerprint, and so does all that refers to it.
 */
internal class Fingerprints(private val isEnabled: (PDOptionalContentGroup) -> Boolean) {

	private val work = DocumentWork.current()
	private val streams = IdentityHashMap<COSStream, ByteArray>()
	private val resources = IdentityHashMap<COSBase?, String>()

	/**
	 * The fingerprint of [items], one after the other. The order of the entries in a dictionary does not matter for it,
	 * and neither do the numbers the document gives its objects.
	 *
	 * @throws java.io.IOException When a stream cannot be read.
	 */
	fun of(vararg items: COSBase?): String = fingerprint(items.toList(), ofPages = true)

	/** The fingerprint of [items], which are what pages are drawn from or, unless [ofPages], a resource of them. */
	private fun fingerprint(items: List<COSBase?>, ofPages: Boolean): String {
		val digest = MessageDigest.getInstance(ALGORITHM)
		val seen = IdentityHashMap<COSBase, Int>()
		items.forEach { digest.add(it, seen, ofPages) }
		return digest.digest().toHexString()
	}

	/**
	 * Add [item] and what it refers to. Every object that is read passes here. What has been added before is in [seen],
	 * numbered in the order it was met, and only its number is added, which tells it from everything else that was met.
	 *
	 * @param isDrawn Whether [item] is a page or the look of an annotation, whose resources others may share.
	 */
	private fun MessageDigest.add(item: COSBase?, seen: MutableMap<COSBase, Int>, isDrawn: Boolean = false) {
		val value = item.resolved()
		seen[value]?.let { return add("seen $it") }
		if (value is COSDictionary || value is COSArray) seen[value] = seen.size
		when (value) {
			is COSDictionary -> addEntries(value, seen, isDrawn)
			is COSArray -> {
				add("[")
				value.forEach { add(it, seen) }
				add("]")
			}
			is COSName -> add(value)
			is COSString -> {
				add("(")
				add(value.bytes)
			}
			is COSInteger -> add("${value.longValue()}")
			is COSFloat -> add(value.oddlyWritten()?.let { "written $it" } ?: "${value.floatValue()}")
			else -> add("$value")
		}
	}

	/** Add the entries of [dictionary], the data if it is a stream, and the state if it is a layer. */
	private fun MessageDigest.addEntries(dictionary: COSDictionary, seen: MutableMap<COSBase, Int>, isDrawn: Boolean) {
		add("<<")
		dictionary.sorted().forEach { (key, value) ->
			add(key)
			if (isDrawn && key == COSName.RESOURCES) addResources(value) else add(value, seen)
		}
		if (dictionary is COSStream && dictionary.hasData()) add(contentsOf(dictionary))
		(PDPropertyList.create(dictionary) as? PDOptionalContentGroup)?.let { add("${isEnabled(it)}") }
		add(">>")
	}

	/**
	 * Add all that [dictionary] gives a name to, each by a fingerprint of its own. A name that is pointed to something
	 * else than before is told by that.
	 */
	private fun MessageDigest.addResources(dictionary: COSBase) {
		(dictionary.resolved() as? COSDictionary)?.sorted()?.forEach { (kind, named) ->
			add(kind)
			(named.resolved() as? COSDictionary)?.sorted()?.forEach { (name, resource) ->
				add(name)
				add(fingerprintOf(resource.resolved()))
			}
			add(">>")
		}
	}

	/** The fingerprint of [resource], which is worked out only once. */
	private fun fingerprintOf(resource: COSBase?): String =
		resources.getOrPut(resource) { fingerprint(listOf(resource), ofPages = false) }

	/**
	 * This number as the document has it, unless it is written as numbers are in a PDF. PDFBox reads one with an
	 * exponent, for example, which a PDF must not have, and another program may take it for something else.
	 */
	private fun COSFloat.oddlyWritten(): String? =
		ByteArrayOutputStream().also(::writePDF).toString(Charsets.ISO_8859_1).takeUnless(NUMBER::matches)

	/** What this refers to, if it is a reference, or else itself. */
	private fun COSBase?.resolved(): COSBase? = if (this is COSObject) getObject() else this

	/** The entries of this dictionary in the order of their keys. */
	private fun COSDictionary.sorted() = entrySet().sortedBy { it.key }

	/** Add [name] by its bytes, as names that differ in them can read the same and still stand for different things. */
	private fun MessageDigest.add(name: COSName) = add("/".encodeToByteArray() + name.bytes)

	/** Add [text] and its length. */
	private fun MessageDigest.add(text: String) = add(text.encodeToByteArray())

	/** Add [bytes] and how many there are. Everything that is added passes here. */
	private fun MessageDigest.add(bytes: ByteArray) {
		work?.step()
		update("${bytes.size}:".encodeToByteArray())
		update(bytes)
	}

	/** What tells the data of [stream] from any other. */
	private fun contentsOf(stream: COSStream): ByteArray = streams.getOrPut(stream) {
		val digest = MessageDigest.getInstance(ALGORITHM)
		stream.createRawInputStream().use { input ->
			val buffer = ByteArray(BUFFER_SIZE)
			generateSequence { input.read(buffer).takeIf { it >= 0 } }.forEach { size ->
				work?.step()
				digest.update(buffer, 0, size)
			}
		}
		digest.digest()
	}

	private companion object {
		const val ALGORITHM = "SHA-256"
		const val BUFFER_SIZE = 8192

		/** How a number that need not be whole is written in a PDF. */
		val NUMBER = Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)")
	}
}
