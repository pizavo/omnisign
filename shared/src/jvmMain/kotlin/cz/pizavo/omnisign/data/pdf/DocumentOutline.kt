package cz.pizavo.omnisign.data.pdf

/**
 * What an operation wants to know of a PDF before it adds a signature or a timestamp to it.
 *
 * @property losesObjectsInUpdate Whether the document would lose objects to the update
 *   ([RepairedDocumentParser.outline]).
 * @property isSigned Whether the document may hold a signature: one of its signature fields is filled in, with a
 *   signature or a document timestamp.
 */
internal data class DocumentOutline(
	val losesObjectsInUpdate: Boolean,
	val isSigned: Boolean,
)
