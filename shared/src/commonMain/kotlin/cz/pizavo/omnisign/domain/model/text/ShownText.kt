package cz.pizavo.omnisign.domain.model.text

/** How many characters of a text [shownInMessage] shows at most. */
private const val MAX_SHOWN_LENGTH = 64

/**
 * The categories of the characters [shownInMessage] and [shownInReport] write as a `\u` escape:
 * control characters, such as the escape that starts a terminal's escape sequence and the line
 * break; format characters, such as the marks that set the direction of text; line and paragraph
 * separators; and surrogates, so that a text cut between the two halves of a character does not end
 * in half of one. [shownInReport], which never cuts a text, keeps the two halves of a whole character
 * unless that character is a format character itself.
 */
private val ESCAPED_CATEGORIES: Set<CharCategory> = setOf(
	CharCategory.CONTROL,
	CharCategory.FORMAT,
	CharCategory.LINE_SEPARATOR,
	CharCategory.PARAGRAPH_SEPARATOR,
	CharCategory.SURROGATE,
)

/**
 * [text], which a document or another file gives, as an error message shows it: cut to its first
 * [MAX_SHOWN_LENGTH] characters and ended with `...` where it is cut, then with each character of
 * the [ESCAPED_CATEGORIES] written as a `\u` escape and each backslash doubled, so that a text that
 * holds the text of an escape does not read like one that holds the character. The CLI prints
 * messages to a terminal, which would act on such a character, an escape sequence or a mark that
 * reverses the text after it, rather than show it, and a log would take a line break for the start
 * of a line of its own. The cut comes first, so that it counts the characters of the text and never
 * splits an escape.
 */
fun shownInMessage(text: String): String {
	val cut = if (text.length > MAX_SHOWN_LENGTH) text.take(MAX_SHOWN_LENGTH) + "..." else text
	return buildString {
		for (char in cut) {
			when {
				char == '\\' -> append("\\\\")
				char.category in ESCAPED_CATEGORIES -> appendEscape(char)
				else -> append(char)
			}
		}
	}
}

/**
 * The code points of the format characters outside the Basic Multilingual Plane, which Unicode 16.0
 * gives to Kaithi number signs, Egyptian hieroglyph and shorthand format controls, musical beam and
 * phrase marks, and the tags, which can spell out a whole text that no font shows. [CharCategory]
 * tells the category of a single [Char] only, never of a character written as two halves, so
 * [shownInReport] looks such a character up here.
 */
private val SUPPLEMENTARY_FORMAT_CHARACTERS: List<IntRange> = listOf(
	0x110BD..0x110BD,
	0x110CD..0x110CD,
	0x13430..0x1343F,
	0x1BCA0..0x1BCA3,
	0x1D173..0x1D17A,
	0xE0001..0xE0001,
	0xE0020..0xE007F,
)

/**
 * [text], which a document or a certificate gives, as a report shows it on a line of its own: each
 * character of the [ESCAPED_CATEGORIES] written as a `\u` escape, except the two halves of a whole
 * character, which stay as they are unless the character is one of the
 * [SUPPLEMENTARY_FORMAT_CHARACTERS], whose halves are written as two escapes. A line break or a
 * terminal's escape sequence in a signer's name would otherwise start a line that reads like one of
 * the report's own, such as a trust tier the signature does not have. Unlike [shownInMessage], it
 * keeps the whole text and leaves backslashes as they are, since a report shows each value in full
 * and a distinguished name writes its own escapes with them. Since an escape holds no character it
 * writes as one, the text it returns comes back from it unchanged.
 */
fun shownInReport(text: String): String = buildString {
	var index = 0
	while (index < text.length) {
		val char = text[index]
		val next = text.getOrNull(index + 1)
		if (char.isHighSurrogate() && next != null && next.isLowSurrogate()) {
			val codePoint = 0x10000 + ((char.code - 0xD800) shl 10) + (next.code - 0xDC00)
			if (SUPPLEMENTARY_FORMAT_CHARACTERS.any { codePoint in it }) {
				appendEscape(char)
				appendEscape(next)
			} else {
				append(char).append(next)
			}
			index += 2
		} else {
			if (char.category in ESCAPED_CATEGORIES) appendEscape(char) else append(char)
			index++
		}
	}
}

/** Append [char] as a `\u` escape: the two characters `\u` and the four hexadecimal digits of [char]. */
private fun StringBuilder.appendEscape(char: Char) {
	append("\\u").append(char.code.toString(16).padStart(4, '0'))
}
