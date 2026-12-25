package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.policy.ValidationPolicy
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pades.validation.PDFDocumentValidatorFactory
import eu.europa.esig.dss.pdfa.validation.PDFADocumentValidator

/**
 * The validator to validate [document] with, which has to be a PDF, under [policy].
 *
 * DSS would also validate a signature or a timestamp that stands in a file of its own. OmniSign validates PDFs, and
 * what one document may cost ([DocumentWork]) is reckoned from what a PDF holds, so any other file is refused before
 * DSS reads it.
 *
 * For a PDF, DSS would always choose the validator that also has veraPDF check the document against PDF/A, because
 * that library is part of OmniSign. The check costs more time and memory than the rest of the validation, and a small
 * document can make it take all the memory there is, while no part of OmniSign's own report comes from it. So a PDF
 * gets that validator only when [policy] asks for the check, which the default policy does not.
 *
 * @throws UnsupportedOperationException When [document] does not start as a PDF does. DSS throws the same for a
 *   document of a kind it does not know.
 */
internal fun validatorFor(document: DSSDocument, policy: ValidationPolicy): PDFDocumentValidator {
	if (!PDFDocumentValidatorFactory().isSupported(document)) {
		throw UnsupportedOperationException("The document does not start with the header of a PDF")
	}
	return if (policy.checksPdfa()) PDFADocumentValidator(document) else PDFDocumentValidator(document)
}

/** Whether this policy limits the PDF/A profiles it accepts, or wants the document to comply with the one it names. */
private fun ValidationPolicy.checksPdfa(): Boolean =
	listOfNotNull(acceptablePDFAProfilesConstraint, pdfaCompliantConstraint).any { it.level != Level.IGNORE }
