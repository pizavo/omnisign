package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork

/**
 * What stands in the file of a PDF one after the other, whether or not a cross-reference leads to it.
 *
 * Objects may hold text that reads like others: a page that explains PDFs, a string, or a whole PDF that is attached
 * without being packed. So each object is read to where it ends, and the next one is looked for from there on. None is
 * built, which makes this cheap enough for a file of any length: the data of a stream is stepped over.
 *
 * @param text The file.
 * @param meter What the numbers count towards that are kept for the lengths of streams.
 * @param numberIn What the object with a number is, if it is a number itself, as the length of a stream may be.
 */
internal class OuterObjects(
	private val text: PdfText,
	private val meter: ObjectMeter,
	private val numberIn: (Long) -> Long?,
) : Sequence<OuterObject> {

	private val work = DocumentWork.current()

	/**
	 * The numbers that are objects of their own, wherever they stand, for the length of a stream that [numberIn] does
	 * not know or tells wrongly, as it may have changed since.
	 */
	private val lengths: Map<Long, List<Long>> by lazy {
		(0 until text.size).asSequence()
			.filter { text[it] == 'o' }
			.mapNotNull(text::objectAt)
			.mapNotNull { found -> text.numberAt(text.skipBlanks(found.end))?.let { found.number to it } }
			.onEach { meter.add(NUMBER) }
			.groupBy({ it.first }, { it.second })
	}

	override fun iterator(): Iterator<OuterObject> = generateSequence(next(0)) { next(it.end) }.iterator()

	/** The first object or table from [start] on, or `null` when there is none. */
	private fun next(start: Int): OuterObject? {
		work?.step()
		var place = start
		while (place < text.size) {
			when (text[place]) {
				'%' -> place =
					if (text.has(END_OF_FILE, place)) place + END_OF_FILE.length - 1 else text.skipLine(place)
				'o' -> text.objectAt(place)?.takeIf { it.place >= start }?.let { return read(it) }
				'x' -> if (text.hasTable(place)) return OuterObject(
					beginning = null, place = place, end = place + PdfText.TABLE.length, isCrossReference = true,
				)
			}
			place++
		}
		return null
	}

	/** The object that begins with [beginning], read to its end, or to the next object if its own end is missing. */
	private fun read(beginning: ObjectBeginning): OuterObject {
		var found = OuterObject(beginning, beginning.place, end = text.size)
		var length: Length? = null
		var depth = 0
		var place = beginning.end
		while (place < text.size) {
			when (text[place]) {
				'(' -> place = endOfString(place) - 1
				'%' -> place = text.skipLine(place)
				'<' -> if (text[place + 1] == '<') depth++.also { place++ }
				'>' -> if (text[place + 1] == '>') depth--.also { place++ }
				'/' -> {
					when {
						text.hasWhole(BYTE_RANGE, place) -> found = found.copy(isSignature = true)
						depth != 1 -> Unit
						text.hasWhole(OBJECT_STREAM, place) -> found = found.copy(holdsObjects = true)
						text.hasWhole(CROSS_REFERENCE, place) -> found = found.copy(isCrossReference = true)
						text.hasWhole(LENGTH, place) -> length = lengthAt(text.skipBlanks(place + LENGTH.length))
					}
					place = text.skipName(place) - 1
				}
				's' -> if (text.has(STREAM, place) && !text.has(END_OF_STREAM, place - "end".length)) {
					place = endOfStream(place + STREAM.length, length) - 1
				}
				'e' -> if (text.has(END, place)) return found.copy(end = place + END.length)
				'o' -> text.objectAt(place)?.takeIf { it.place >= beginning.end }
					?.let { return found.copy(end = it.place) }
				'x' -> if (text.hasTable(place)) return found.copy(end = place)
			}
			place++
		}
		return found
	}

	/** Where the string ends that begins at [start], or the place behind its bracket when it never ends. */
	private fun endOfString(start: Int): Int {
		var depth = 0
		var place = start
		while (place < text.size) {
			if ((place - start) % CHARACTERS_PER_CHECK == 0) work?.check()
			when (text[place++]) {
				'\\' -> place++
				'(' -> depth++
				')' -> if (--depth == 0) return place
			}
		}
		return start + 1
	}

	/** The length at [place], or `null` if there is none: a number, or a reference to the object that is one. */
	private fun lengthAt(place: Int): Length? {
		val number = text.numberAt(place) ?: return null
		val generation = text.skipBlanks(text.skipDigits(place))
		val mark = text.skipBlanks(text.skipDigits(generation))
		return Length(number, isReference = text.numberAt(generation) != null && text[mark] == 'R')
	}

	/**
	 * Where the data of a stream ends that begins in the line behind [start]. It has the [length] that its dictionary
	 * says if it ends there, and goes on to the first word for an end otherwise, as PDFBox reads it.
	 */
	private fun endOfStream(start: Int, length: Length?): Int {
		var data = start
		while (text[data] == ' ') data++
		if (text[data] == '\r') data++
		if (text[data] == '\n') data++
		val told = when {
			length == null -> emptySequence()
			!length.isReference -> sequenceOf(length.value)
			else -> sequenceOf(numberIn(length.value)).filterNotNull() +
				Sequence { lengths[length.value].orEmpty().iterator() }
		}
		return told.map { data + it }.filter { it in 1..text.size }.map { it.toInt() }
			.firstOrNull { text.has(END_OF_STREAM, text.skipBlanks(it)) }
			?: (data until text.size).firstOrNull {
				text[it] == 'e' && (text.has(END_OF_STREAM, it) || text.has(END, it))
			}
			?: text.size
	}

	/** What a stream says of its length: the [value], or that this is the number of the object that is the length. */
	private class Length(val value: Long, val isReference: Boolean)

	private companion object {
		const val STREAM = "stream"
		const val END_OF_STREAM = "endstream"
		const val END = "endobj"
		const val END_OF_FILE = "%%EOF"
		const val LENGTH = "/Length"
		const val BYTE_RANGE = "/ByteRange"
		const val OBJECT_STREAM = "/ObjStm"
		const val CROSS_REFERENCE = "/XRef"
		const val CHARACTERS_PER_CHECK = 65_536

		/** What it takes to keep an object that is a number. */
		const val NUMBER = 170L
	}
}
