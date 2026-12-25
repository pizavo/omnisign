package cz.pizavo.omnisign.data.pdf

/**
 * How much of the memory a PDF may take up. PDFBox keeps all it reads of one in memory.
 *
 * What the document unpacks to and what is made of it have limits of their own, since either can be out of proportion
 * to the file: a kilobyte can unpack to a megabyte, and an object takes up some hundred bytes even if its text is two
 * bytes long or shared with others.
 *
 * @property stream The most bytes one stream may unpack to.
 * @property together The most bytes all streams may unpack to, each counted once however often it is read.
 * @property objects About how much memory, in bytes, the objects of one state of the document may take, and as much
 *   again what DSS copies from it to keep.
 */
data class UnpackingLimits(val stream: Long, val together: Long, val objects: Long) {

	companion object {
		private const val MEBIBYTE = 1024L * 1024

		/** How many times its size a document may unpack to. */
		private const val RATIO = 16

		/** How many times the size of the document its objects may take. */
		private const val OBJECTS_RATIO = 128

		/** The part of the memory of the program that the objects may take, as DSS has several states open at once. */
		private const val PARTS_OF_MEMORY = 4

		/**
		 * The limits for reading the signatures of a document of [size] bytes, their certificates and revocation
		 * data, and the structure of the document, in a program that may use [memory] bytes.
		 *
		 * What an honest document holds unpacks to a few times its packed size. A mebibyte comes on top for a small
		 * document, whose cross-reference table may pack much better. The largest revocation lists there are take tens
		 * of megabytes.
		 *
		 * The objects of an honest document take up to 125 times its size: so do those that describe the structure of
		 * a long text for people who cannot see it, as they pack best. There are up to some 270,000 of them within
		 * the limit, enough for more than a thousand pages.
		 */
		fun forDocument(size: Long, memory: Long = Runtime.getRuntime().maxMemory()): UnpackingLimits {
			val most = MEBIBYTE + RATIO * size
			return UnpackingLimits(
				stream = minOf(128 * MEBIBYTE, most),
				together = minOf(256 * MEBIBYTE, most),
				objects = minOf(512 * MEBIBYTE, 64 * MEBIBYTE + OBJECTS_RATIO * size, memory / PARTS_OF_MEMORY),
			)
		}
	}
}
