package cz.pizavo.omnisign.data.repository

/**
 * This document, whose last signature or timestamp says that it covers [more] bytes than it does. No key is needed for
 * that. Nothing else in the document changes or moves, but that signature or timestamp does not verify any more.
 *
 * The document has to be one that PDFBox signed, which leaves room for longer numbers.
 */
internal fun ByteArray.withClaimedLength(more: Int): ByteArray {
	val text = toString(Charsets.ISO_8859_1)
	val range = Regex("""/ByteRange \[(\d+ \d+ \d+) (\d+)] *""").findAll(text).last()
	val (before, covered) = range.destructured
	val claim = "/ByteRange [$before ${covered.toInt() + more}]".padEnd(range.value.length)
	check(claim.length == range.value.length) { "The document has no room for a claim of $more bytes more" }
	return text.replaceRange(range.range, claim).toByteArray(Charsets.ISO_8859_1)
}
