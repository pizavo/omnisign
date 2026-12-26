package cz.pizavo.omnisign.data.pdf

/**
 * The bytes of the file [pdf] as text, for what PDFBox does not tell of it: where something stands in it that no
 * cross-reference leads to.
 */
internal class PdfText(private val pdf: ByteArray) {

	/** How long the text is. */
	val size: Int get() = pdf.size

	/** The character at [place], or one that means nothing in a PDF where the text has ended. */
	operator fun get(place: Int): Char = if (place in pdf.indices) (pdf[place].toInt() and 0xff).toChar() else NOTHING

	/** Whether [word] stands at [place]. */
	fun has(word: String, place: Int): Boolean =
		place >= 0 && place + word.length <= pdf.size && word.indices.all { get(place + it) == word[it] }

	/** Whether [word] stands at [place] and does not go on behind it. */
	fun hasWhole(word: String, place: Int): Boolean =
		has(word, place) && !isRegular(get(place + word.length))

	/** The first place from [place] on that is no blank. */
	fun skipBlanks(place: Int): Int {
		var next = place
		while (isBlank(get(next))) next++
		return next
	}

	/** The end of the name whose slash is at [place]. */
	fun skipName(place: Int): Int {
		var next = place + 1
		while (isRegular(get(next))) next++
		return next
	}

	/** The end of the line that [place] is in. */
	fun skipLine(place: Int): Int {
		var next = place
		while (next < pdf.size && get(next) != '\n' && get(next) != '\r') next++
		return next
	}

	/** The first place from [place] on that is no digit. */
	fun skipDigits(place: Int): Int {
		var next = place
		while (get(next) in '0'..'9') next++
		return next
	}

	/** The whole number at [place], or `null` if there is none or it is longer than any that PDFBox reads there. */
	fun numberAt(place: Int): Long? = parse(place until skipDigits(place))

	/** The object whose number and generation stand in front of the word `obj` at [place], or `null` if none do. */
	fun objectAt(place: Int): ObjectBeginning? {
		if (!has(OBJECT, place)) return null
		val generation = digitsBefore(place) ?: return null
		val number = digitsBefore(generation.first) ?: return null
		return ObjectBeginning(
			number = parse(number) ?: return null,
			generation = parse(generation)?.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: return null,
			place = number.first,
			end = place + OBJECT.length,
		)
	}

	/** Whether a cross-reference table begins at [place]. */
	fun hasTable(place: Int): Boolean =
		has(TABLE, place) && isBlank(get(place + TABLE.length)) && (place == 0 || isBlank(get(place - 1)))

	/** Where the digits stand that end before the blanks in front of [place], or `null` if there are none. */
	private fun digitsBefore(place: Int): IntRange? {
		var last = place - 1
		while (isBlank(get(last))) last--
		var first = last
		while (get(first) in '0'..'9') first--
		return if (last == place - 1 || first == last) null else first + 1..last
	}

	/** The number whose digits stand in [places], or `null` if there are none or too many. */
	private fun parse(places: IntRange): Long? =
		if (places.count() !in 1..MAX_DIGITS) null else places.fold(0L) { value, at -> value * 10 + (get(at) - '0') }

	companion object {
		/** What a cross-reference table begins with. */
		const val TABLE = "xref"

		/** What stands behind the number and the generation of an object. */
		private const val OBJECT = "obj"

		/** The most digits a number has, as a place in the file, which PDFBox takes no more of. */
		private const val MAX_DIGITS = 10

		private const val NOTHING = '\uFFFF'
		private const val DELIMITERS = "()<>[]{}/%"

		/** Whether [character] can be a part of a name or of a word. */
		private fun isRegular(character: Char): Boolean =
			character != NOTHING && !isBlank(character) && character !in DELIMITERS

		/** Whether [character] is a blank in a PDF. */
		fun isBlank(character: Char): Boolean = when (character) {
			' ', '\n', '\r', '\t', '\u000C', '\u0000' -> true
			else -> false
		}
	}
}
