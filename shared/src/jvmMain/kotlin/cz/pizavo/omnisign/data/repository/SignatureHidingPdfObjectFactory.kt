package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService

/**
 * The PDF object factory for a service that signs or extends a document. It is [factory], except that DSS does not see
 * the signatures that would stop it ([withoutSignaturesThatStopDss]) when it looks for those to extend.
 *
 * They stay in the document. Whoever reads it afterwards uses [factory] itself, and finds them.
 */
class SignatureHidingPdfObjectFactory(private val factory: IPdfObjFactory) : IPdfObjFactory by factory {

	override fun newPAdESSignatureService(): PDFSignatureService {
		val service = factory.newPAdESSignatureService()
		return object : PDFSignatureService by service {
			override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> =
				service.getRevisions(document, pwd).withoutSignaturesThatStopDss()
		}
	}
}
