package cz.pizavo.omnisign.domain.model.value

/**
 * The units [byteSizeText] writes a size in, the largest first, each with the number of bytes it stands for. They are
 * binary multiples, as the server's guide counts its upload limit, so that its default of 104 857 600 bytes reads as
 * 100 MB there and here alike.
 */
private val BYTE_SIZE_UNITS = listOf("GB" to (1L shl 30), "MB" to (1L shl 20), "KB" to (1L shl 10))

/**
 * The fewest whole units in which [byteSizeText] writes a size that is not a whole number of them, so that rounding
 * it down takes off less than a tenth.
 */
private const val MIN_ROUNDED_UNITS = 10L

/**
 * [bytes] as a person reads a size, such as `100 MB`, in a whole number, so that it needs no decimal separator and
 * reads alike in every language the apps speak. It is written in the largest unit of [BYTE_SIZE_UNITS] that [bytes]
 * is a whole number of, or of which it comes to [MIN_ROUNDED_UNITS] or more, rounded down, so that a limit written
 * so is never more than the limit and less than a tenth below it; and in bytes, `B`, when no unit fits.
 */
fun byteSizeText(bytes: Long): String {
	val (unit, size) = BYTE_SIZE_UNITS.firstOrNull { (_, size) ->
		bytes >= size && (bytes % size == 0L || bytes / size >= MIN_ROUNDED_UNITS)
	} ?: return "$bytes B"
	return "${bytes / size} $unit"
}
