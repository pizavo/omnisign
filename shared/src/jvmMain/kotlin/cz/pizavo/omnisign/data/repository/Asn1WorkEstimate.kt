package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.cades.CAdESUtils
import eu.europa.esig.dss.spi.OID
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.DurationUnit

/**
 * About how long the steps take that DSS makes with one ASN.1 object, such as a certificate, a revocation list or
 * a signature, and that need far more time than its size suggests while they call nothing back.
 *
 * There are seven kinds of them:
 * - Java brings the accents that follow one another in a name into a fixed order, for which it compares each with
 *   those before it.
 * - Things that an identifier tells apart, such as the extensions of a certificate or the attributes of a signature,
 *   stand in a list that DSS searches for each of them, and for each of them again.
 * - DSS sorts the attributes of a signature for each look at one of them, and reads two timestamps each time it
 *   compares the attributes that carry them.
 * - A name is a list of parts. Java and DSS compare names part by part, each time after they have written both
 *   anew, and nothing limits how many names a document compares.
 * - The attributes of a signature can hold references to certificates or revocation data, most of them by a digest.
 *   DSS compares each with everything it has of that kind, in several places, and here it counts as if a document
 *   had as much of it as references. How a document spreads them over attributes and lists makes no difference.
 * - DSS writes some numbers in decimal, such as the serial number of a certificate or the number of a revocation
 *   list, and that takes the longer for each digit the more of them there are.
 * - An identifier is written in decimal too, by BouncyCastle for each extension and attribute that it reads and by
 *   DSS for its reports. It can have 4096 bytes.
 *
 * An honest object has two or three accents in a row, a dozen extensions, a timestamp, names with less than ten
 * parts, a reference or two, identifiers of up to 40 bytes and serial numbers of 20 bytes. So few count for next to
 * nothing here, while a number that no honest object needs counts as if it took for ever.
 * An object that is not well-formed is estimated up to the place where that shows, since nothing reads it further.
 *
 * @param encoded The object, in DER or BER.
 * @param maxJoins How many objects may lie in one another that are each cut into pieces, as BER allows it. The
 *   deepest that DSS reads is an extension of a certificate in an OCSP answer.
 */
class Asn1WorkEstimate(private val encoded: ByteArray, private val maxJoins: Int = 2) {

	private var nanoseconds = 0.0
	private var marks = 0
	private var references = 0

	/** The time that all such steps take together. */
	val time: Duration by lazy {
		walk(0, encoded.size, MAX_DEPTH, parent = SEQUENCE)
		addList(references)
		nanoseconds.nanoseconds
	}

	/**
	 * Add up what the elements of a [parent] from [from] to [until] take, or those up to the mark that closes them
	 * when its length is not given, and return where they end.
	 */
	private fun walk(from: Int, until: Int, depth: Int, parent: Int): Int {
		var position = from
		var members = 0
		var timestamps = 0
		var timestampBytes = 0.0
		while (position < until) {
			val element = elementAt(position, until) ?: return until
			if (element.tag == END_OF_CONTENTS) {
				position = element.from
				break
			}
			if (parent == SET || element.tag == SET || element.tag == SEQUENCE && isListed(element, parent)) members++
			if (element.tag in MARKS_OF_REFERENCES && parent != OCTETS_IN_PIECES) marks++
			val identifier = if (element.tag == SEQUENCE) identifierIn(element) else null
			val marksBefore = marks
			val next = walkInto(element, position, depth, parent) ?: return until
			if (identifier in ATTRIBUTES_OF_REFERENCES) references += marks - marksBefore
			if (identifier in ATTRIBUTES_OF_TIMESTAMPS) {
				timestamps++
				timestampBytes += next - position
			}
			position = next
		}
		addList(members)
		addTimestamps(timestamps, timestampBytes, members)
		return position
	}

	/** Add up what a list of [members] takes that DSS searches for each of them, and for each of them again. */
	private fun addList(members: Int) {
		if (members > ORDINARY) nanoseconds += NANOSECONDS_PER_MEMBER * members.toDouble().pow(3)
	}

	/**
	 * Add up what it takes to sort [attributes] once for each look at one of them, and to look for each of the
	 * [timestamps] among them, which have [bytes] together.
	 */
	private fun addTimestamps(timestamps: Int, bytes: Double, attributes: Int) {
		val looks = 2.0 * timestamps * attributes
		if (timestamps > 1) nanoseconds += looks * NANOSECONDS_PER_BYTE * (timestamps - 1) * bytes
		if (attributes > ORDINARY) nanoseconds += looks * NANOSECONDS_PER_PAIR * attributes.toDouble().pow(2)
	}

	/**
	 * Add up what the content of [element], which begins at [position] in a [parent], takes, and return where it
	 * ends, or `null` when that cannot be told.
	 */
	private fun walkInto(element: Element, position: Int, depth: Int, parent: Int): Int? {
		if (element.tag and CONSTRUCTED != 0) {
			if (depth == 0) return element.until
			val until = walk(element.from, element.until ?: encoded.size, depth - 1, element.tag)
			if (element.tag == OCTETS_IN_PIECES && parent != OCTETS_IN_PIECES) addPieces(position, until)
			return element.until ?: until
		}
		val until = element.until ?: return null
		if (until - element.from > MAX_NUMBER_BYTES && isNumber(element, parent)) nanoseconds = Double.POSITIVE_INFINITY
		if (element.tag in IDENTIFIERS) addIdentifier(until - element.from)
		if (element.tag == TEXT) addAccents(String(encoded, element.from, until - element.from, Charsets.UTF_8))
		if (element.tag == OCTETS && parent != OCTETS_IN_PIECES && depth > 0 && holdsObject(element, until)) {
			walk(element.from, until, depth - 1, OCTETS)
		}
		return until
	}

	/** Add up what an object takes that is cut into the pieces from [from] to [until]. */
	private fun addPieces(from: Int, until: Int) {
		if (maxJoins == 0) return
		runCatching { ASN1OctetString.getInstance(encoded.copyOfRange(from, until)).octets }
			.onSuccess { nanoseconds += Asn1WorkEstimate(it, maxJoins - 1).time.toDouble(DurationUnit.NANOSECONDS) }
	}

	/** Add up what an identifier of [bytes] takes. */
	private fun addIdentifier(bytes: Int) {
		if (bytes > ORDINARY) nanoseconds += NANOSECONDS_PER_IDENTIFIER_BYTE * bytes.toDouble().pow(2)
	}

	/** Add up what the accents in [text] take. */
	private fun addAccents(text: String) {
		var row = 0
		var index = 0
		while (index <= text.length) {
			val character = if (index < text.length) text.codePointAt(index) else 0
			if (isAccent(character)) {
				row++
			} else {
				if (row > ORDINARY) nanoseconds += NANOSECONDS_PER_ACCENT * row.toDouble().pow(2)
				row = 0
			}
			index += Character.charCount(character)
		}
	}

	/** The element that begins at [position], or `null` when none does that is complete before [until]. */
	private fun elementAt(position: Int, until: Int): Element? {
		val tag = encoded[position].toInt() and 0xFF
		var next = position + 1
		if (tag and LONG_TAG == LONG_TAG) {
			while (next < until && encoded[next] < 0) next++
			next++
		}
		if (next >= until) return null
		val length = encoded[next++].toInt() and 0xFF
		if (length == UNKNOWN_LENGTH) return Element(tag, next, null)
		if (length < UNKNOWN_LENGTH) return Element(tag, next, next + length).takeIf { next + length <= until }
		val content = next + (length and 0x7F)
		if (content > until) return null
		var size = 0L
		while (next < content) {
			size = (size shl 8) or (encoded[next++].toLong() and 0xFF)
			if (size > until - content) return null
		}
		return Element(tag, content, content + size.toInt())
	}

	/** The identifier that [element] holds first, or `null` when it holds something else there. */
	private fun identifierIn(element: Element): ASN1ObjectIdentifier? {
		if (!element.holdsFirst(IDENTIFIER)) return null
		val identifier = elementAt(element.from, element.until ?: encoded.size) ?: return null
		return identifier.until?.let { until ->
			runCatching { ASN1ObjectIdentifier.fromContents(encoded.copyOfRange(identifier.from, until)) }.getOrNull()
		}
	}

	/** Whether a [parent] that holds [element], a sequence, is a list that DSS searches for each of its members. */
	private fun isListed(element: Element, parent: Int): Boolean =
		element.holdsFirst(IDENTIFIER) || parent == SEQUENCE && REFERENCES.any { element.holdsFirst(it) }

	/**
	 * Whether [element], which stands in a [parent], is a number. How many times a certificate allows or excludes a
	 * name is one without its usual tag.
	 */
	private fun isNumber(element: Element, parent: Int): Boolean =
		element.tag == NUMBER || parent == SEQUENCE && element.tag in LIMITS_OF_NAMES

	/** Whether an object lies in the octets of [element], which ends at [until]: a sequence, or a number alone. */
	private fun holdsObject(element: Element, until: Int): Boolean =
		element.holdsFirst(SEQUENCE) || element.holdsFirst(NUMBER) && elementAt(element.from, until)?.until == until

	/** Whether this element holds one of the kind [tag] first. */
	private fun Element.holdsFirst(tag: Int): Boolean =
		from < (until ?: encoded.size) && encoded[from].toInt() and 0xFF == tag

	/** An element of the kind [tag] whose content lies from [from] to [until], which is `null` when not given. */
	private class Element(val tag: Int, val from: Int, val until: Int?)

	companion object {
		/** How deep the parts of an object may lie in one another. BouncyCastle reads none that lie deeper. */
		private const val MAX_DEPTH = 64

		private const val END_OF_CONTENTS = 0x00
		private const val NUMBER = 0x02
		private const val OCTETS = 0x04
		private const val IDENTIFIER = 0x06
		private const val TEXT = 0x0C
		private const val TIME = 0x18
		private const val LONG_TAG = 0x1F
		private const val CONSTRUCTED = 0x20
		private const val OCTETS_IN_PIECES = 0x24
		private const val SEQUENCE = 0x30
		private const val SET = 0x31
		private const val UNKNOWN_LENGTH = 0x80

		/** The tags of an identifier: its usual one, and that of one among the alternative names of a certificate. */
		private val IDENTIFIERS = listOf(IDENTIFIER, 0x88)

		/** The tags of the least and the most times that a certificate allows or excludes a name. */
		private val LIMITS_OF_NAMES = 0x80..0x81

		/** The most bytes that a number may have, twice as many as those of the largest keys that OmniSign uses. */
		private const val MAX_NUMBER_BYTES = 2_048

		/** What a reference begins with: a digest, or first the algorithm that made it. */
		private val REFERENCES = listOf(OCTETS, OCTETS_IN_PIECES, SEQUENCE)

		/** What each reference holds once: a digest, or the time of an OCSP answer. Some hold both. */
		private val MARKS_OF_REFERENCES = listOf(OCTETS, OCTETS_IN_PIECES, TIME)

		/** The attributes that refer to certificates or revocation data. */
		private val ATTRIBUTES_OF_REFERENCES = setOf(
			PKCSObjectIdentifiers.id_aa_signingCertificate,
			PKCSObjectIdentifiers.id_aa_signingCertificateV2,
			PKCSObjectIdentifiers.id_aa_ets_certificateRefs,
			PKCSObjectIdentifiers.id_aa_ets_revocationRefs,
			OID.attributeCertificateRefsOid,
			OID.attributeRevocationRefsOid,
		)

		/** The attributes that carry timestamps. */
		private val ATTRIBUTES_OF_TIMESTAMPS = CAdESUtils.getTimestampOids().toSet()

		/** The most accents in a row, members of a list and bytes of an identifier that count for nothing. */
		private const val ORDINARY = 32

		/** About how long it takes to compare one accent with one before it, in all the places that do so. */
		private const val NANOSECONDS_PER_ACCENT = 10.0

		/** About how long it takes to look at one member of a list, in all the places that do so. */
		private const val NANOSECONDS_PER_MEMBER = 10.0

		/** About how long each byte of an identifier takes for each byte it has, in all the places that write it. */
		private const val NANOSECONDS_PER_IDENTIFIER_BYTE = 8.0

		/** About how long it takes to read one byte of a timestamp for each comparison with another. */
		private const val NANOSECONDS_PER_BYTE = 12.0

		/** About how long it takes to compare two attributes, one of which carries no timestamp. */
		private const val NANOSECONDS_PER_PAIR = 30.0

		/** The sound marks of the narrow Japanese letters, which Java turns into accents. */
		private val NARROW_SOUND_MARKS = 0xFF9E..0xFF9F

		private val ACCENTS =
			setOf(Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK)

		/** Whether Java may move [character] when it brings the accents of a name into a fixed order. */
		private fun isAccent(character: Int): Boolean =
			Character.getType(character).toByte() in ACCENTS || character in NARROW_SOUND_MARKS
	}
}
