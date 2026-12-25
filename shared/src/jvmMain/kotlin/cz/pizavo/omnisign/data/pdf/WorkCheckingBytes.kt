package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentTooCostlyError
import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.io.RandomAccessReadBuffer

/**
 * The bytes of [pdf] for a parser of PDFBox. They ask on the way whether there is computing time left for the document,
 * as PDFBox can read the same ones over and over without coming to an object. Outside an operation with a limit they
 * ask nobody.
 *
 * A read throws a [DocumentTooCostlyError] when there is none left. PDFBox passes that on, as it does every [Error].
 */
internal class WorkCheckingBytes(pdf: ByteArray) : RandomAccessReadBuffer(pdf) {

	private val work = DocumentWork.current()
	private var reads = 0

	override fun read(): Int {
		count()
		return super.read()
	}

	override fun read(target: ByteArray, offset: Int, length: Int): Int {
		count()
		return super.read(target, offset, length)
	}

	/** Ask for the time once in a while. */
	private fun count() {
		if (++reads % READS_PER_CHECK == 0) work?.check()
	}

	private companion object {
		const val READS_PER_CHECK = 4096
	}
}
