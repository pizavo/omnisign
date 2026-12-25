package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSMessageDigest
import eu.europa.esig.dss.pades.PAdESCommonParameters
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
 *
 * Before DSS opens a document, the [UnpackingBudget] in force counts its objects. That holds for every state of it,
 * as an earlier one can name objects that the last one does not, and for one that is about to be signed. What DSS
 * makes of a document while it signs or extends it holds little more than the document, and is not counted.
 */
class WorkCheckingPdfSignatureService(
	mode: PDFServiceMode,
	signatureDrawerFactory: PdfBoxSignatureDrawerFactory,
) : PdfBoxSignatureService(mode, signatureDrawerFactory) {

	override fun computeDigest(toSignDocument: DSSDocument, parameters: PAdESCommonParameters): DSSMessageDigest {
		UnpackingBudget.current?.countObjects(toSignDocument)
		return super.computeDigest(toSignDocument, parameters)
	}

	override fun loadPdfDocumentReader(dssDocument: DSSDocument, passwordProtection: CharArray?): PdfDocumentReader {
		UnpackingBudget.current?.countObjects(dssDocument)
		val work = DocumentWork.current() ?: return super.loadPdfDocumentReader(dssDocument, passwordProtection)
		work.check()
		return WorkCheckingPdfReader(super.loadPdfDocumentReader(dssDocument, passwordProtection), work)
	}
}
