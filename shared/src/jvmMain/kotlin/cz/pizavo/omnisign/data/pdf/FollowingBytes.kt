package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.ByteRange
import eu.europa.esig.dss.spi.DSSUtils

private val WHITE_SPACE = byteArrayOf(0, 9, 10, 12, 13, 32)
private val END_OF_FILE = "%%EOF".encodeToByteArray()

/**
 * Whether this document goes on after what a signature with [range] covers. White space and marks for the end of the
 * file add nothing to a PDF, so they do not count.
 */
internal fun DSSDocument.goesOnAfter(range: ByteRange): Boolean {
	val bytes = (this as? InMemoryDocument)?.bytes ?: DSSUtils.toByteArray(this)
	var index = maxOf(0, range.secondPartStart + range.secondPartEnd)
	while (index < bytes.size) {
		index += when {
			bytes[index] in WHITE_SPACE -> 1
			END_OF_FILE.indices.all { bytes.getOrNull(index + it) == END_OF_FILE[it] } -> END_OF_FILE.size
			else -> return true
		}
	}
	return false
}
