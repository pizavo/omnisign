package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.policy.ValidationPolicy
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdfa.validation.PDFADocumentValidator
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.validation.SignedDocumentValidator

/**
 * The validator to validate [document] with under [policy].
 *
 * DSS recognizes the kind of document, and refuses one it does not know. For a PDF it would always choose the
 * validator that also has veraPDF check the document against PDF/A, because that library is part of OmniSign. The
 * check costs more time and memory than the rest of the validation, and a small document can make it take all the
 * memory there is, while no part of OmniSign's own report comes from it. So a PDF gets that validator only when
 * [policy] asks for the check, which the default policy does not.
 *
 * DSS also knows signatures that stand in a file of their own. It reads such a file as it is, so what works with its
 * parts is checked here, as [WorkCheckingPdfReader] does for the signatures in a PDF.
 *
 * @throws UnsupportedOperationException When [document] is of no kind DSS knows.
 */
internal fun validatorFor(document: DSSDocument, policy: ValidationPolicy): SignedDocumentValidator {
	val recognized = SignedDocumentValidator.fromDocument(document)
	return when {
		recognized !is PDFDocumentValidator ->
			recognized.also { DocumentWork.current()?.checkBeforeReading(DSSUtils.toByteArray(document)) }
		policy.checksPdfa() -> PDFADocumentValidator(document)
		else -> PDFDocumentValidator(document)
	}
}

/** Whether this policy limits the PDF/A profiles it accepts, or wants the document to comply with the one it names. */
private fun ValidationPolicy.checksPdfa(): Boolean =
	listOfNotNull(acceptablePDFAProfilesConstraint, pdfaCompliantConstraint).any { it.level != Level.IGNORE }
