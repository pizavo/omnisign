package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision

/**
 * The PDF object factory for work on a document without the timestamps that do harm, as nobody trusts their servers
 * ([UntrustedTimestamp]). It is [factory], except that DSS does not see the document timestamps whose DSS identifiers
 * are [hidden].
 *
 * DSS takes from the revisions of a document which timestamps cover a signature, when it was made at the latest, which
 * revocation data its level asks for, and whether an archive timestamp seals that data. So all of these come out as if
 * the hidden timestamps were not there. Whoever reads a document for one operation has to hide the same ones each time,
 * or a level read after an extension would not be the one the extension went by. They stay in the document.
 */
internal class TimestampHidingPdfObjectFactory(
	private val factory: IPdfObjFactory,
	private val hidden: Set<String>,
) : IPdfObjFactory by factory {

	override fun newPAdESSignatureService(): PDFSignatureService {
		val service = factory.newPAdESSignatureService()
		return object : PDFSignatureService by service {
			override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> =
				service.getRevisions(document, pwd)
					.filterNot { it is PdfDocTimestampRevision && it.timestampToken.dssIdAsString in hidden }
		}
	}
}
