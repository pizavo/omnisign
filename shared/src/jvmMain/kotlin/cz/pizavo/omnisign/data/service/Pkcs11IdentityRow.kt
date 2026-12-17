package cz.pizavo.omnisign.data.service

/**
 * Field count of a worker identity row: label, serial number, slot ID.
 */
private const val IDENTITY_ROW_FIELDS = 3

/**
 * Field count of an identity row without the slot ID, which earlier workers wrote.
 */
private const val LEGACY_IDENTITY_ROW_FIELDS = 2

/**
 * Write [identity] as the `label\tserialNumber\tslotId` row a [Pkcs11ProbeWorker] prints for
 * it, with a backslash, tab, line feed or carriage return in the label or the serial number
 * escaped as `\\`, `\t`, `\n` or `\r`.
 *
 * A token's label is set by whoever initialised the token, so it may hold the tab that
 * separates the fields or a line break that would end the row; escaped, it stays within its
 * field and [parseIdentityRow] reads it back as it was.
 */
internal fun formatIdentityRow(identity: Pkcs11TokenIdentity): String =
	"${escapeRowField(identity.label)}\t${escapeRowField(identity.serialNumber)}\t${identity.slotId}"

/**
 * Read a row [formatIdentityRow] wrote back into a [Pkcs11TokenIdentity] of the library at
 * [libraryPath], undoing the escapes in its label and serial number.
 *
 * A row of two fields, without the slot ID, takes slot `0`, as does a slot ID that is not a
 * number; a row of any other number of fields is not an identity row, and gives `null`.
 *
 * @param line One line of a probe worker's output.
 * @param libraryPath The library the worker probed.
 */
internal fun parseIdentityRow(line: String, libraryPath: String): Pkcs11TokenIdentity? {
	val fields = line.split('\t')
	if (fields.size != IDENTITY_ROW_FIELDS && fields.size != LEGACY_IDENTITY_ROW_FIELDS) return null
	return Pkcs11TokenIdentity(
		label = unescapeRowField(fields[0]),
		serialNumber = unescapeRowField(fields[1]),
		libraryPath = libraryPath,
		slotId = fields.getOrNull(2)?.toLongOrNull() ?: 0L,
	)
}

/**
 * Escape the backslashes, tabs, line feeds and carriage returns in [value] for an identity row.
 */
private fun escapeRowField(value: String): String = buildString {
	for (character in value) {
		when (character) {
			'\\' -> append("\\\\")
			'\t' -> append("\\t")
			'\n' -> append("\\n")
			'\r' -> append("\\r")
			else -> append(character)
		}
	}
}

/**
 * Undo [escapeRowField]: a backslash followed by `t`, `n` or `r` becomes a tab, a line feed or
 * a carriage return, followed by any other character that character, and a lone backslash at
 * the end stays as it is.
 */
private fun unescapeRowField(value: String): String = buildString {
	var index = 0
	while (index < value.length) {
		val character = value[index]
		val next = value.getOrNull(index + 1)
		if (character == '\\' && next != null) {
			append(
				when (next) {
					't' -> '\t'
					'n' -> '\n'
					'r' -> '\r'
					else -> next
				},
			)
			index += 2
		} else {
			append(character)
			index++
		}
	}
}
