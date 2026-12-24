package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pdf.PDFServiceMode
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory

/**
 * A [PdfBoxNativeObjectFactory] whose services are [WorkCheckingPdfSignatureService]s, set up as DSS sets up its
 * own.
 */
class WorkCheckingPdfObjectFactory : PdfBoxNativeObjectFactory() {

	override fun newPAdESSignatureService(): PDFSignatureService = service(PDFServiceMode.SIGNATURE)

	override fun newContentTimestampService(): PDFSignatureService = service(PDFServiceMode.CONTENT_TIMESTAMP)

	override fun newSignatureTimestampService(): PDFSignatureService = service(PDFServiceMode.SIGNATURE_TIMESTAMP)

	override fun newArchiveTimestampService(): PDFSignatureService = service(PDFServiceMode.ARCHIVE_TIMESTAMP)

	/** The service for [mode], with the settings of this factory. */
	private fun service(mode: PDFServiceMode): PDFSignatureService =
		configure(WorkCheckingPdfSignatureService(mode, signatureDrawerFactory))
}
