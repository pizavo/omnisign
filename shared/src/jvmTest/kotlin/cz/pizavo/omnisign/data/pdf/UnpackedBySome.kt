package cz.pizavo.omnisign.data.pdf

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * [content] packed for the filter `FlateDecode` in a way that not all programs can read. The two bytes at the
 * beginning say that a dictionary is needed to unpack the rest. Java unpacks nothing then, while PDFBox skips them and
 * reads [content].
 */
internal fun unpackedBySome(content: String): ByteArray {
	val packed = ByteArrayOutputStream()
	DeflaterOutputStream(packed, Deflater(Deflater.DEFAULT_COMPRESSION, true)).use {
		it.write(content.encodeToByteArray())
	}
	return byteArrayOf(0x78, 0x20) + packed.toByteArray()
}
