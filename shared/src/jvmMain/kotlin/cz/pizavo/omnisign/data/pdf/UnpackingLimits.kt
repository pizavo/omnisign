package cz.pizavo.omnisign.data.pdf

/**
 * How much data the compressed streams of a PDF may unpack to.
 *
 * PDFBox keeps all it unpacks in memory, and a kilobyte can unpack to a megabyte. The limits hold what comes out of the
 * streams. What PDFBox makes of it takes more: an object is up to some 45 times the size of its text in a stream that
 * holds objects of the document, as with an empty array.
 *
 * @property stream The most bytes one stream may unpack to.
 * @property together The most bytes all streams may unpack to, each counted once however often it is read.
 */
data class UnpackingLimits(val stream: Long, val together: Long) {

	companion object {
		private const val MEBIBYTE = 1024L * 1024

		/** How many times its size a document may unpack to. */
		private const val RATIO = 16

		/**
		 * The limits for reading the signatures of a document of [size] bytes, their certificates and revocation
		 * data, and the structure of the document.
		 *
		 * What an honest document holds unpacks to a few times its packed size. A mebibyte comes on top for a small
		 * document, whose cross-reference table may pack much better. The largest revocation lists there are take tens
		 * of megabytes.
		 */
		fun forDocument(size: Long): UnpackingLimits {
			val most = MEBIBYTE + RATIO * size
			return UnpackingLimits(stream = minOf(128 * MEBIBYTE, most), together = minOf(256 * MEBIBYTE, most))
		}
	}
}
