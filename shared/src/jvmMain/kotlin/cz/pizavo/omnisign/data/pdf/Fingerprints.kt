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
 * @param places What the document has a name for, if it can have any.
 * @param isEnabled Whether the document shows the contents of a layer. A layer that is switched on or off has another
 *   fingerprint, and so does all that refers to it.
 */
internal class Fingerprints(
	private val places: NamedPlaces? = null,
	private val isEnabled: (PDOptionalContentGroup) -> Boolean,
) {

	private val work = DocumentWork.current()
	private val streams = IdentityHashMap<COSStream, ByteArray>()
	private val resources = IdentityHashMap<COSBase?, String>()

	/**
	 * The fingerprint of [items], one after the other. The order of the entries in a dictionary does not matter for it,
	 * and neither do the numbers the document gives its objects.
	 *
	 * @throws java.io.IOException When a stream cannot be read.
	 */
	fun of(vararg items: COSBase?): String = fingerprint(items.toList(), Role.DRAWN)

	/**
	 * The fingerprint of [part], which is the entries of an annotation or a form field. It can lead to pages, fields
	 * and other annotations, and through them to the whole document. The number of such an object counts and not what
	 * is in it, since that is compared by itself. Where the part names a place by the name the document has for it,
	 * the place counts too.
	 *
	 * @throws java.io.IOException When a stream cannot be read.
	 */
	fun ofPart(part: COSDictionary): String = fingerprint(listOf(part), Role.PART)

	/**
	 * The fingerprint of [resource], such as a font, which is worked out only once.
	 *
	 * @throws java.io.IOException When a stream cannot be read.
	 */
	fun ofResource(resource: COSBase?): String =
		resources.getOrPut(resource) { fingerprint(listOf(resource), Role.OTHER) }

	/** The fingerprint of [items], each of which has the role [role]. */
	private fun fingerprint(items: List<COSBase?>, role: Role): String {
		val digest = MessageDigest.getInstance(ALGORITHM)
		val seen = IdentityHashMap<COSBase, Int>()
		items.forEach { digest.add(it, seen, role) }
		return digest.digest().toHexString()
	}

	/**
	 * Add [item] and what it refers to. Every object that is read passes here. What has been added before is in [seen],
	 * numbered in the order it was met, and only its number is added, which tells it from everything else that was met.
	 */
	private fun MessageDigest.add(item: COSBase?, seen: MutableMap<COSBase, Int>, role: Role) {
		val value = item.resolved()
		if (role == Role.NAMED && value is COSDictionary && value !is COSStream) {
			(item as? COSObject)?.key?.let { return add("at $it") }
		}
		seen[value]?.let { return add("seen $it") }
		if (value is COSDictionary || value is COSArray) seen[value] = seen.size
		when (value) {
			is COSDictionary -> addEntries(value, seen, role)
			is COSArray -> {
				add("[")
				value.forEach { add(it, seen, if (role == Role.DRAWN) Role.OTHER else role) }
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
	private fun MessageDigest.addEntries(dictionary: COSDictionary, seen: MutableMap<COSBase, Int>, role: Role) {
		val isPart = (role == Role.PART || role == Role.NAMED) && dictionary !is COSStream
		add("<<")
		dictionary.sorted().forEach { (key, value) ->
			add(key)
			when {
				role == Role.DRAWN && key == COSName.RESOURCES -> addResources(value)
				isPart && dictionary.namesAnotherUnder(key) -> {
					add(value, seen, Role.NAMED)
					if (key in NAMES_A_PLACE) {
						places?.under(value.resolved())?.forEach { add(it.resolved(), seen, Role.NAMED) }
					}
				}
				isPart -> add(value, seen, Role.PART)
				else -> add(value, seen, Role.OTHER)
			}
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
				add(ofResource(resource.resolved()))
			}
			add(">>")
		}
	}

	/**
	 * Whether this annotation, form field or action names something under [key] that it does not have in it. The keys
	 * of [NAMES_ANOTHER_IN] do so in one kind of action only and stand for a part of what they are in elsewhere, such
	 * as the attached document that an action opens.
	 */
	private fun COSDictionary.namesAnotherUnder(key: COSName): Boolean =
		key in NAMES_ANOTHER || NAMES_ANOTHER_IN[key]?.let { it == getCOSName(COSName.S) } ?: false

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

	/** What an object is to the document, which decides how it counts. */
	private enum class Role {
		/** A page or the look of an annotation, whose resources others may share. */
		DRAWN,

		/** What an annotation or a form field has in it. */
		PART,

		/** What an annotation or a form field names, but does not have in it. */
		NAMED,

		/** Anything else. */
		OTHER,
	}

	private companion object {
		/** The entries of an annotation and of an action through which they name a place, also by a name it has. */
		val NAMES_A_PLACE = setOf(COSName.DEST, COSName.D, COSName.getPDFName("SD"))

		/**
		 * The entries of an annotation, of a form field and of an action through which they name a page, an annotation,
		 * a field or an element of the structure.
		 */
		val NAMES_ANOTHER = NAMES_A_PLACE + setOf(
			COSName.P, COSName.PARENT, COSName.KIDS, COSName.POPUP, COSName.IRT, COSName.PG, COSName.FIELDS,
			COSName.getPDFName("AN"), COSName.getPDFName("TA"),
		)

		/** The other entries through which an action does so, each with its kind: a field and a part of an article. */
		val NAMES_ANOTHER_IN = mapOf(COSName.T to COSName.getPDFName("Hide"), COSName.B to COSName.getPDFName("Thread"))

		const val ALGORITHM = "SHA-256"
		const val BUFFER_SIZE = 8192
	}
}
