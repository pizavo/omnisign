package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pades.validation.PdfObjectKey
import eu.europa.esig.dss.pdf.PdfArray
import eu.europa.esig.dss.pdf.PdfDict
import eu.europa.esig.dss.pdf.PdfObject
import java.io.InputStream

/**
 * The PDF dictionary [dict], which checks [work] as it is read, and so does every dictionary and array in it.
 */
class WorkCheckingPdfDict(private val dict: PdfDict, private val work: DocumentWork) : PdfDict by dict {

	override fun getAsDict(name: String): PdfDict? {
		work.step()
		return dict.getAsDict(name)?.let { WorkCheckingPdfDict(it, work) }
	}

	override fun getAsArray(name: String): PdfArray? {
		work.step()
		return dict.getAsArray(name)?.let { WorkCheckingPdfArray(it, work) }
	}

	override fun getObject(name: String): PdfObject? {
		work.step()
		return dict.getObject(name).checking(work)
	}

	override fun getObjectKey(name: String): PdfObjectKey? {
		work.step()
		return dict.getObjectKey(name)
	}

	/**
	 * The names of the entries, unless looking for each of them among all the others, as DSS does next, takes longer
	 * than the document may.
	 */
	override fun list(): Array<String> =
		dict.list().also { names -> work.checkBeforeComparing(names.size, names.sumOf { it.length.toLong() }, 2.0) }

	/** The object in this stream, unless working with it takes longer than the document may. */
	override fun getStreamBytes(): ByteArray? = dict.streamBytes?.also(work::checkBeforeReading)

	override fun getRawStreamSize(): Long {
		work.check()
		return dict.rawStreamSize
	}

	override fun createRawInputStream(): InputStream? {
		work.check()
		return dict.createRawInputStream()
	}

	override fun toString(): String = dict.toString()
}

/** This object, as one that checks [work] when it is a dictionary or an array. */
internal fun PdfObject?.checking(work: DocumentWork): PdfObject? = when (this) {
	is PdfDict -> WorkCheckingPdfDict(this, work)
	is PdfArray -> WorkCheckingPdfArray(this, work)
	else -> this
}
