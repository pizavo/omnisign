package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pdf.AnnotationBox
import eu.europa.esig.dss.pdf.PdfSignatureFieldPositionChecker

/**
 * DSS's check of where a visible signature goes, which does not take an error in rounding for a signature that reaches
 * past the edge of its page. DSS turns the position on a rotated page, so that a box right at its edge can come out
 * some hundred-thousandths of a unit beyond it.
 */
internal class RoundingPositionChecker : PdfSignatureFieldPositionChecker() {

	override fun checkSignatureFieldAgainstPageDimensions(signatureFieldBox: AnnotationBox, pageBox: AnnotationBox) =
		super.checkSignatureFieldAgainstPageDimensions(
			signatureFieldBox,
			AnnotationBox(
				pageBox.minX - TOLERANCE, pageBox.minY - TOLERANCE, pageBox.maxX + TOLERANCE, pageBox.maxY + TOLERANCE,
			),
		)

	companion object {
		/** How far beyond the edge a box may come out, in PDF user units: less than anyone can see. */
		const val TOLERANCE = 0.01f
	}
}
