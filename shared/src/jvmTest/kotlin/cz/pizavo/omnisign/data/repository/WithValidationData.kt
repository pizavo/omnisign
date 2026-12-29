package cz.pizavo.omnisign.data.repository

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import java.io.ByteArrayOutputStream

/**
 * This document with [contents] in front of what the [entry] of its validation data (`/DSS`) holds, such as `Certs`,
 * which anybody can write there. The data stays as it is otherwise, and begins with these if the document has none.
 *
 * @param signature The name of the signature in whose own part of the data (`/VRI`) they are to stand.
 */
internal fun ByteArray.withValidationData(
	entry: String,
	vararg contents: ByteArray,
	signature: String? = null,
): ByteArray = Loader.loadPDF(this).use { pdf ->
	val changed = mutableListOf<COSBase>()

	/** The dictionary called [name] in this one, which gets one if it has none. */
	fun COSDictionary.part(name: String): COSDictionary =
		(getCOSDictionary(COSName.getPDFName(name)) ?: COSDictionary().also { setItem(name, it) })
			.also { changed += it }

	val catalog = pdf.documentCatalog.cosObject.also { changed += it }
	val data = catalog.part("DSS").let { if (signature == null) it else it.part("VRI").part(signature) }
	val streams = contents.map { content ->
		pdf.document.createCOSStream().apply { createOutputStream().use { it.write(content) } }
	}
	val before = data.getCOSArray(COSName.getPDFName(entry)) ?: COSArray()
	data.setItem(entry, COSArray().apply { (streams + before.toList()).forEach(::add) })
	(changed + streams).forEach { (it as COSDictionary).isNeedToBeUpdated = true }
	ByteArrayOutputStream().also { pdf.saveIncremental(it) }.toByteArray()
}
