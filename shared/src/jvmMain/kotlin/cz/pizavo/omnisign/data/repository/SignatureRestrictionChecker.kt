package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import eu.europa.esig.dss.enumerations.CertificationPermission
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pades.SignatureFieldParameters
import eu.europa.esig.dss.pades.exception.ProtectedDocumentException
import eu.europa.esig.dss.pades.validation.PdfSignatureField
import eu.europa.esig.dss.pdf.PAdESConstants
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.PdfPermissionsChecker
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader

/**
 * DSS's [PdfPermissionsChecker], which reports a refusal by the document's signature restrictions as
 * a [SignatureRestrictionException], and refuses for every lock that allows no changes.
 *
 * DSS checks two things before it signs a PDF. [checkDocumentPermissions] reads the permissions of an
 * encrypted document opened without its owner password, and [checkSignatureRestrictionDictionaries]
 * reads the certification and the locks earlier signatures set. Both refuse with the same
 * [ProtectedDocumentException], so without this checker a document locked against further signatures
 * cannot be told apart from an encrypted one. DSS skips the restriction check when it adds a
 * document timestamp, so only signing meets it.
 *
 * A lock names the fields that its signature locks, and since PDF 2.0 its `P` can restrict the whole document as
 * a certification does. Where a lock names single fields, DSS does not read `P`: a new field is none of them. It
 * would sign a document whose lock allows no changes at all, and the earlier signature would be reported as one
 * with forbidden changes from then on. Here such a lock counts whatever fields it names, once its own field is
 * signed. Its `P` is read from the document itself, as DSS knows it only of a lock that states its type, which a
 * lock does not have to.
 */
class SignatureRestrictionChecker : PdfPermissionsChecker() {

	/**
	 * Refuse [document] if it does not allow a new signature, with the exception with which DSS refuses it once it
	 * prepares one, so that nobody unlocks a key for it first. What a document allows depends on nothing about the
	 * signature, as each gets a field of its own.
	 *
	 * This reads the document once more. Ask it only of one that may forbid a signature
	 * ([DocumentInputErrorDetector.outline]).
	 */
	fun checkNewSignature(document: DSSDocument) {
		UnpackingBudget.current?.countObjects(document)
		val newField = SignatureFieldParameters()
		PdfBoxDocumentReader(document).use {
			checkDocumentPermissions(it, newField)
			checkSignatureRestrictionDictionaries(it, newField)
		}
	}

	/**
	 * Run DSS's check of the signature restrictions and look for a lock that allows no changes, and raise the
	 * refusal of either as a [SignatureRestrictionException] with DSS's message.
	 */
	override fun checkSignatureRestrictionDictionaries(
		documentReader: PdfDocumentReader,
		fieldParameters: SignatureFieldParameters,
	) {
		try {
			super.checkSignatureRestrictionDictionaries(documentReader, fieldParameters)
			if (documentReader.extractSigDictionaries().any { it.signatureFields.any(::locksDocument) }) {
				alertOnForbiddenSignatureCreation("Lock dictionary does not permit a new signature creation!")
			}
		} catch (refusal: ProtectedDocumentException) {
			throw SignatureRestrictionException(refusal.message)
		}
	}

	/** Whether the lock of the signed [field] allows no changes to the document. */
	private fun locksDocument(field: PdfSignatureField): Boolean =
		field.dictionary.getAsDict(PAdESConstants.LOCK_NAME)?.getNumberValue(PAdESConstants.PERMISSIONS_NAME)
			?.toInt() == CertificationPermission.NO_CHANGE_PERMITTED.code
}
