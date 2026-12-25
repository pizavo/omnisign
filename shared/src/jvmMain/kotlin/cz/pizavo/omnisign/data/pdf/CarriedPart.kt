package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * Something that a document carries and that no page shows. DSS takes a change of it for a filled-in form, which its
 * default policy says nothing of, so nobody would learn that it was exchanged after somebody had signed.
 *
 * @property message What a report says of a signature or a timestamp after which it was changed.
 */
enum class CarriedPart(val message: MessageKey) {
	/** The files that are attached to the document, such as the data of an invoice. */
	ATTACHMENTS(MessageKey.VALIDATION_ATTACHMENTS_CHANGED),

	/** The scripts and the other actions that a program runs when it opens the document or somebody uses a form. */
	SCRIPTS(MessageKey.VALIDATION_SCRIPTS_CHANGED),
}
