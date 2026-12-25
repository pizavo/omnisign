package cz.pizavo.omnisign.data.pdf

/**
 * Thrown before a PDF is opened when PDFBox would make more of its objects than the [UnpackingLimits] in force allow.
 *
 * It is no [java.io.IOException], because PDFBox answers one with a search of the whole file for objects and goes on.
 */
class ObjectsTooLargeException :
	RuntimeException("The objects of the document take more memory than is spent on one document")
