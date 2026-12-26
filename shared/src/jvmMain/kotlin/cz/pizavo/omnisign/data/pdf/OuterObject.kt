package cz.pizavo.omnisign.data.pdf

/**
 * Something that stands in the file of a PDF by itself ([OuterObjects]): an object, or a cross-reference table.
 *
 * @property beginning What the object begins with, or `null` for a table.
 * @property place Where it begins.
 * @property end Where it ends.
 * @property isCrossReference Whether it is a cross-reference, as a table or as a stream.
 * @property isSignature Whether it is the value of a signature or of a document timestamp. It says which bytes of the
 *   file it covers, so it is never packed.
 * @property holdsObjects Whether it is a stream with objects packed into it.
 */
internal data class OuterObject(
	val beginning: ObjectBeginning?,
	val place: Int,
	val end: Int,
	val isCrossReference: Boolean = false,
	val isSignature: Boolean = false,
	val holdsObjects: Boolean = false,
)
