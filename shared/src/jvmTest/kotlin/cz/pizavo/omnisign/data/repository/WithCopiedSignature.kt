package cz.pizavo.omnisign.data.repository

/**
 * This document with an update that adds a copy of its first signature, in a second field of the same name. No key is
 * needed for that. DSS gives both the same identifier, as that is made of the name of the field, the claimed signing
 * time, the certificate and the value of the signature.
 *
 * The document has to be one that PDFBox signed, which writes what it adds with each object on its own.
 *
 * @param more How many bytes more than the original the copy says that it covers. Unless that is 0, it does not verify.
 * @param before Whether the copy says so of the bytes before the signature rather than of those after it.
 * @param isFirst Whether the field of the copy comes before the others rather than after them.
 * @param type The type of what is copied: a signature, or a document timestamp.
 */
internal fun ByteArray.withCopiedSignature(
	more: Int = -1,
	before: Boolean = false,
	isFirst: Boolean = false,
	type: String = "/Sig",
): ByteArray {
	val text = toString(Charsets.ISO_8859_1)
	val objects = Regex("""(?s)\n(\d+) 0 obj\s(.*?)\sendobj""").findAll(text)
		.associate { it.groupValues[1].toInt() to it.groupValues[2] }
	val signature = objects.entries.first { "/ByteRange" in it.value && "/Type $type\n" in it.value }
	val field = objects.entries.first { "/FT /Sig" in it.value && "/V ${signature.key} 0 R" in it.value }.value
	val form = objects.entries.single { "/Fields [" in it.value }
	val number = Regex("""/Size (\d+)""").findAll(text).maxOf { it.groupValues[1].toInt() }
	val copies = mapOf(
		number to field.replace("/V ${signature.key} 0 R", "/V ${number + 1} 0 R"),
		number + 1 to signature.value.replace(Regex("""/ByteRange \[([\d ]+)]""")) { found ->
			val range = found.groupValues[1].trim().split(' ').mapTo(mutableListOf()) { it.toInt() }
			range[if (before) 1 else 3] += more
			range.joinToString(" ", "/ByteRange [", "]")
		},
		form.key to form.value.replace(Regex("""/Fields \[([^]]*)]""")) {
			val others = it.groupValues[1]
			"/Fields [" + (if (isFirst) "$number 0 R $others" else "$others $number 0 R") + "]"
		},
	)
	val update = StringBuilder("\n")
	val rows = copies.toSortedMap().map { (key, value) ->
		val place = text.length + update.length
		update.append("$key 0 obj\n$value\nendobj\n")
		"$key 1\n%010d 00000 n \n".format(place)
	}
	val ofLast = listOf("""/Root \d+ 0 R""", """/Info \d+ 0 R""", """/ID ?\[[^]]*]""")
		.mapNotNull { Regex(it).findAll(text).lastOrNull()?.value }.joinToString("")
	val previous = text.substringAfterLast("startxref").trim().lines().first().trim()
	val table = "xref\n${rows.joinToString("")}trailer\n<</Size ${number + 2}/Prev $previous$ofLast>>\n" +
		"startxref\n${text.length + update.length}\n%%EOF\n"
	return (text + update + table).toByteArray(Charsets.ISO_8859_1)
}
