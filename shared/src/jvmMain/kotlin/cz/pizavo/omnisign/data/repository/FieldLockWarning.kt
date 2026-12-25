package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.enumerations.PdfLockAction
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pades.validation.PdfSignatureDictionary
import eu.europa.esig.dss.pdf.PAdESConstants
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader

/** The locks that a field which is new in the document falls under: all fields, and all but those they name. */
private val LOCKS_ON_NEW_FIELDS = setOf(PdfLockAction.ALL, PdfLockAction.EXCLUDE)

/**
 * The warning that a program may take a document timestamp of [extended] for a change that a signature forbids, or
 * `null` when none can: no signature that is older than such a timestamp locks the fields a document does not have yet.
 *
 * A document timestamp comes with a field of its own. PDF 2.0 does not count the timestamp as a change of the document,
 * but DSS compares the names of the fields alone, and so OmniSign's own report says that the document has changes the
 * lock forbids. That is left so. DSS tells the changes it finds apart by where they are, and keeps one of two that
 * replace nothing at the same place, so a field left out here could take another one with it that only looks like it.
 *
 * @throws java.io.IOException when the document cannot be read.
 */
internal fun fieldLockWarning(extended: DSSDocument): LocalizableText? {
	UnpackingBudget.current?.countObjects(extended)
	val signatures = PdfBoxDocumentReader(extended).use { it.extractSigDictionaries() }
	val timestamps = signatures.filter { it.type == PAdESConstants.TIMESTAMP_TYPE }
	return LocalizableText.of(MessageKey.WARNING_TIMESTAMP_FIELD_LOCKED)
		.takeIf { signatures.any { lock -> lock.locksNewFields() && timestamps.any { it.end > lock.end } } }
}

/** Whether this signature, by what it says itself or by the lock of its field, locks fields that are new. */
private fun PdfSignatureDictionary.locksNewFields(): Boolean =
	(signatureFields.map { it.lockDictionary } + fieldMDP).any { it?.action in LOCKS_ON_NEW_FIELDS }

/** Where what this signature covers after itself begins in the document, which is later for each newer signature. */
private val PdfSignatureDictionary.end: Int get() = byteRange.secondPartStart
