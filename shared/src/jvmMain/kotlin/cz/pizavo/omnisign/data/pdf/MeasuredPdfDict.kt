package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.pdf.PdfArray
import eu.europa.esig.dss.pdf.PdfDict

/**
 * The PDF dictionary [dict], which tells [meter] of every stream that is read through it or through what is in it.
 *
 * DSS reads the certificates and the revocation data of a document this way and keeps what it reads. It does so anew
 * each time the document names them, and a document can name the same ones for thousands of signatures.
 */
internal class MeasuredPdfDict(private val dict: PdfDict, private val meter: ObjectMeter) : PdfDict by dict {

	override fun getAsDict(name: String): PdfDict? = dict.getAsDict(name)?.let { MeasuredPdfDict(it, meter) }

	override fun getAsArray(name: String): PdfArray? =
		dict.getAsArray(name)?.let { MeasuredPdfArray(it, meter, copies = if (name in CRL_ARRAYS) 1 else PARSED) }

	override fun getStreamBytes(): ByteArray? = dict.streamBytes?.also { meter.addStream(it.size, copies = 1) }

	private companion object {
		/** The names of the arrays of revocation lists, which DSS keeps as they are. */
		val CRL_ARRAYS = setOf("CRLs", "CRL")

		/** How many times its size a certificate or an OCSP answer takes, which is parsed. */
		const val PARSED = 3
	}
}
