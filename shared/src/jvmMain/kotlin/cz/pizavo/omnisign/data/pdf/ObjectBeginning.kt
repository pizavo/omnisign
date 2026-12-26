package cz.pizavo.omnisign.data.pdf

/**
 * What an object in a PDF begins with, as `12 0 obj` ([PdfText.objectAt]).
 *
 * @property number The number of the object.
 * @property generation Which of the objects that have had this number it is.
 * @property place Where the number stands.
 * @property end Where the text of the object begins.
 */
internal class ObjectBeginning(val number: Long, val generation: Int, val place: Int, val end: Int)
