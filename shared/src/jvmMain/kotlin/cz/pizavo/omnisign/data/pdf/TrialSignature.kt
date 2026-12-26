package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.pdfparser.PDFParser
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import java.io.ByteArrayOutputStream

/**
 * Adds a signature without a value to the PDF [pdf], to see beforehand what signing or extending it would change.
 *
 * DSS leaves it to PDFBox to write the signature or the timestamp into the document, and PDFBox writes parts of it anew
 * for that, as it understands them: the catalog, the form and the first page. What it does not understand it drops.
 * This has it do the same, so that a document that would lose something can be told before anything is spent on it.
 */
internal class TrialSignature(private val pdf: ByteArray) {

	/**
	 * The document with the signature, or `null` when PDFBox cannot add one. The operation then fails for the same
	 * reason, and tells what it is.
	 */
	@Suppress("TooGenericExceptionCaught")
	fun signed(): ByteArray? = try {
		PDFParser(WorkCheckingBytes(pdf)).parse().use { document ->
			document.addSignature(PDSignature()) { ByteArray(0) }
			ByteArrayOutputStream(pdf.size).also(document::saveIncremental).toByteArray()
		}
	} catch (_: Exception) {
		null
	}
}
