package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pades.validation.PdfObjectKey
import eu.europa.esig.dss.pdf.PdfArray
import eu.europa.esig.dss.pdf.PdfDict
import eu.europa.esig.dss.pdf.PdfObject

/**
 * The PDF array [array], which checks [work] as it is read, and so does every dictionary and array in it.
 */
class WorkCheckingPdfArray(private val array: PdfArray, private val work: DocumentWork) : PdfArray by array {

	override fun getObjectKey(i: Int): PdfObjectKey? {
		work.step()
		return array.getObjectKey(i)
	}

	/** The object in the stream at [i], unless working with it takes longer than the document may. */
	override fun getStreamBytes(i: Int): ByteArray? = array.getStreamBytes(i)?.also(work::checkBeforeReading)

	override fun getAsDict(i: Int): PdfDict? {
		work.step()
		return array.getAsDict(i)?.let { WorkCheckingPdfDict(it, work) }
	}

	override fun getObject(i: Int): PdfObject? {
		work.step()
		return array.getObject(i).checking(work)
	}

	override fun toString(): String = array.toString()
}
