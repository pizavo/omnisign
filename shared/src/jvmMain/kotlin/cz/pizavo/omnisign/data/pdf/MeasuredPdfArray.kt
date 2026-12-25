package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.pdf.PdfArray

/**
 * The PDF array [array], which tells [meter] of every stream that is read from it (see [MeasuredPdfDict]).
 *
 * @param copies How many times its size a stream takes once DSS has read it.
 */
internal class MeasuredPdfArray(
	private val array: PdfArray,
	private val meter: ObjectMeter,
	private val copies: Int,
) : PdfArray by array {

	override fun getStreamBytes(i: Int): ByteArray? = array.getStreamBytes(i)?.also { meter.addStream(it.size, copies) }
}
