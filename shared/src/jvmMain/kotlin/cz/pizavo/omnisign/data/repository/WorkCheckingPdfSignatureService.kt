package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pdf.PDFServiceMode
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxSignatureService
import eu.europa.esig.dss.pdf.pdfbox.visible.PdfBoxSignatureDrawerFactory

/**
 * DSS's [PdfBoxSignatureService], which also checks the current [DocumentWork] whenever it opens the document and,
 * through a [WorkCheckingPdfReader], while it reads it.
 *
 * DSS opens a document that carries signatures several times for each of them, at the state that the signature
 * covers, and compares every object of that state with the document as it is now.
 */
class WorkCheckingPdfSignatureService(
	mode: PDFServiceMode,
	signatureDrawerFactory: PdfBoxSignatureDrawerFactory,
) : PdfBoxSignatureService(mode, signatureDrawerFactory) {

	override fun loadPdfDocumentReader(dssDocument: DSSDocument, passwordProtection: CharArray?): PdfDocumentReader {
		val work = DocumentWork.current() ?: return super.loadPdfDocumentReader(dssDocument, passwordProtection)
		work.check()
		return WorkCheckingPdfReader(super.loadPdfDocumentReader(dssDocument, passwordProtection), work)
	}
}
