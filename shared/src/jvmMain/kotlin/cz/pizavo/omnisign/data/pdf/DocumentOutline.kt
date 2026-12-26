package cz.pizavo.omnisign.data.pdf

/**
 * What an operation wants to know of a PDF before it adds a signature or a timestamp to it.
 *
 * @property losesObjectsInUpdate Whether the document would lose something to the update, be it pages, attachments,
 *   earlier signatures or its encryption ([RepairedDocumentParser]).
 * @property isSigned Whether the document may hold a signature: one of its signature fields is filled in, with a
 *   signature or a document timestamp.
 * @property mayForbidSignature Whether the document has anything that can forbid a new signature: a signature, whose
 *   field may lock the document, or permissions, as a certified and an encrypted document have.
 */
internal data class DocumentOutline(
	val losesObjectsInUpdate: Boolean,
	val isSigned: Boolean,
	val mayForbidSignature: Boolean,
)
