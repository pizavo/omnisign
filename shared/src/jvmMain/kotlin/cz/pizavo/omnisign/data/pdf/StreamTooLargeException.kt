package cz.pizavo.omnisign.data.pdf

import java.io.IOException

/**
 * Thrown while a stream of a PDF is unpacked that goes over the [UnpackingLimits] in force.
 *
 * It is an [IOException] so that PDFBox and DSS treat the stream as one they cannot read, and give up on it. Many of
 * their callers go on without the stream, so [UnpackingBudget.exceeded] has to be asked afterwards.
 */
class StreamTooLargeException :
	IOException("A stream of the document unpacks to more data than is read from one document")
