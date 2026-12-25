package cz.pizavo.omnisign.domain.model.value

/** The tag of a UTF8String. */
private const val UTF8_STRING = 0x0C

/** The tag of a BMPString, whose characters are written in two bytes each. */
private const val BMP_STRING = 0x1E

/** The tag of a UniversalString, whose characters are written in four bytes each. */
private const val UNIVERSAL_STRING = 0x1C

/**
 * The tags of the string types whose characters are written in one byte each: NumericString,
 * PrintableString, TeletexString, IA5String, VisibleString and GeneralString. A TeletexString is
 * read as ISO 8859-1, which is what certificates hold in it.
 */
private val SINGLE_BYTE_STRINGS = setOf(0x12, 0x13, 0x14, 0x16, 0x1A, 0x1B)

/** The bytes a character of a UniversalString is written in. */
private const val UNIVERSAL_CHARACTER_LENGTH = 4

/** The bytes the tag and the first byte of the length take. */
private const val HEADER_LENGTH = 2

/** The bit that marks a length written in the bytes after it, whose number the other bits give. */
private const val LONG_LENGTH = 0x80

/** The most bytes a length is read from, which is enough for 64 KiB. */
private const val LONGEST_LENGTH = 2

/** The bits of a byte. */
private const val BYTE_BITS = 8

/** The mask that reads a byte as an unsigned number. */
private const val BYTE_MASK = 0xFF

/** The first code point that UTF-16 writes as two characters. */
private const val FIRST_SUPPLEMENTARY = 0x10000

/** The last code point there is. */
private const val LAST_CODE_POINT = 0x10FFFF

/** The bits of a supplementary code point that the second of its two characters holds. */
private const val LOW_SURROGATE_BITS = 10

/** The mask of [LOW_SURROGATE_BITS]. */
private const val LOW_SURROGATE_MASK = 0x3FF

/**
 * The text of the string that [der] holds in its DER encoding, a tag, a length and the characters,
 * or `null` when [der] is of a type that holds no text, or is no complete encoding of one value.
 *
 * @param der The DER encoding of one value.
 * @return The text, which may be empty, or `null`.
 */
internal fun derStringText(der: ByteArray): String? {
    val content = derContentOf(der) ?: return null
    return when (der[0].toInt()) {
        UTF8_STRING -> runCatching { content.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        BMP_STRING -> charactersOf(content, Char.SIZE_BYTES)?.joinToString("") { it.toChar().toString() }
        UNIVERSAL_STRING -> universalText(content)
        in SINGLE_BYTE_STRINGS -> content.joinToString("") { unsigned(it).toChar().toString() }
        else -> null
    }
}

/**
 * The content of the value that [der] encodes, without its tag and length, or `null` when its length
 * is not that of the rest of [der], or is written in more than [LONGEST_LENGTH] bytes.
 */
private fun derContentOf(der: ByteArray): ByteArray? {
    if (der.size < HEADER_LENGTH) return null
    val first = unsigned(der[1])
    val lengthBytes = if (first < LONG_LENGTH) 0 else first - LONG_LENGTH
    val header = HEADER_LENGTH + lengthBytes
    if (lengthBytes > LONGEST_LENGTH || der.size < header) return null
    val length = if (lengthBytes == 0) first else numberIn(der.copyOfRange(HEADER_LENGTH, header))
    return der.copyOfRange(header, der.size).takeIf { it.size == length }
}

/** The numbers that [content] writes in [width] bytes each, or `null` when some bytes are left over. */
private fun charactersOf(content: ByteArray, width: Int): List<Int>? =
    if (content.size % width == 0) content.toList().chunked(width) { numberIn(it.toByteArray()) } else null

/** The text of a UniversalString that holds [content], or `null` when it holds a number that is no code point. */
private fun universalText(content: ByteArray): String? =
    charactersOf(content, UNIVERSAL_CHARACTER_LENGTH)
        ?.takeIf { codePoints -> codePoints.all { it in 0..LAST_CODE_POINT } }
        ?.joinToString("", transform = ::characterText)

/** The one or two characters that UTF-16 writes [codePoint] as. */
private fun characterText(codePoint: Int): String {
    if (codePoint < FIRST_SUPPLEMENTARY) return codePoint.toChar().toString()
    val offset = codePoint - FIRST_SUPPLEMENTARY
    val high = Char.MIN_HIGH_SURROGATE + (offset shr LOW_SURROGATE_BITS)
    val low = Char.MIN_LOW_SURROGATE + (offset and LOW_SURROGATE_MASK)
    return "$high$low"
}

/** The number that [bytes] write, the most significant first. */
private fun numberIn(bytes: ByteArray): Int =
    bytes.fold(0) { number, byte -> (number shl BYTE_BITS) or unsigned(byte) }

/** [byte] as a number from 0 to 255. */
private fun unsigned(byte: Byte): Int = byte.toInt() and BYTE_MASK
