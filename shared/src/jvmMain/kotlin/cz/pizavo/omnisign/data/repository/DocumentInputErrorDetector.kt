package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.CountingParser
import cz.pizavo.omnisign.data.pdf.DocumentOutline
import cz.pizavo.omnisign.data.pdf.ObjectMeter
import cz.pizavo.omnisign.data.pdf.PdfText
import cz.pizavo.omnisign.data.pdf.RepairedDocumentParser
import cz.pizavo.omnisign.data.pdf.TrialSignature
import cz.pizavo.omnisign.data.pdf.UnlistedObjects
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UpdateComparison
import cz.pizavo.omnisign.data.pdf.WorkCheckingBytes
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.exception.InvalidPasswordException
import eu.europa.esig.dss.pades.exception.ProtectedDocumentException
import eu.europa.esig.dss.spi.exception.IllegalInputException
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.io.RandomAccessRead
import org.apache.pdfbox.pdfparser.PDFParser
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException as PdfBoxInvalidPasswordException
import org.apache.pdfbox.pdmodel.encryption.StandardSecurityHandler
import java.io.IOException
import java.util.Arrays

/**
 * Classifies input-document failures that arise during a PAdES operation (signing, extension or
 * validation): an encrypted / password-protected PDF, a PDF locked against further signatures, or
 * input that is not a PDF at all or a PDF nothing can read.
 *
 * [isEncrypted] and [isLocked] walk the full cause chain and key off exception types, DSS's own,
 * PDFBox's and the [SignatureRestrictionException] that [SignatureRestrictionChecker] raises, so they
 * are independent of message wording and DSS version. [looksLikePdf] is a cheap structural
 * pre-check on the raw bytes, run before the document is handed to DSS so a non-PDF is reported with
 * a clear, actionable error instead of DSS's generic input exception.
 *
 * DSS throws a single, overloaded `IllegalInputException` for many unrelated conditions ("not a
 * PDF", "no signature to extend", a malformed byte range, …), so classifying that type as
 * "malformed" is deliberately avoided: it cannot tell a corrupt file apart from a valid one the
 * operation simply cannot be applied to. Such residual failures surface as the operation's generic
 * error instead. [isUnreadable], for validation, and [isDamaged], for the other operations, therefore
 * never go by an exception alone: they also look at the document, which has to bear out that it is the
 * one at fault.
 */
class DocumentInputErrorDetector {

	/**
	 * Whether [exception] — or any exception in its cause chain — signals an encrypted or
	 * password-protected PDF that cannot be modified (DSS `ProtectedDocumentException` /
	 * `InvalidPasswordException`), or that cannot be opened without its password (the
	 * `InvalidPasswordException` of PDFBox, which DSS replaces with its own but which reaches a caller
	 * that opens the document with PDFBox itself).
	 *
	 * A [SignatureRestrictionException] does not count, though it is a `ProtectedDocumentException`:
	 * it is about a document locked against further signatures, which [isLocked] reports.
	 */
	fun isEncrypted(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }
			.any {
				(it is ProtectedDocumentException && it !is SignatureRestrictionException) ||
						it is InvalidPasswordException ||
						it is PdfBoxInvalidPasswordException
			}

	/**
	 * Whether [exception], with which an operation on the document [bytes] ended, is the encryption of that
	 * document, be it with a password, which [isEncrypted] tells by the exception alone, or for the holders
	 * of certificates. For the latter PDFBox throws an `IOException` like that for a damaged document, as it
	 * would need a key store to open it, so there [bytes] have to bear it out.
	 */
	fun isEncrypted(exception: Throwable, bytes: ByteArray): Boolean =
		isEncrypted(exception) || (hasInputOutputError(exception) && isEncryptedWithoutPassword(bytes))

	/**
	 * Whether [exception] — or any exception in its cause chain — is the [SignatureRestrictionException]
	 * raised when the document's certification or an earlier signature's lock forbids a new signature.
	 */
	fun isLocked(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }.any { it is SignatureRestrictionException }

	/**
	 * Whether [bytes] carry a PDF header (`%PDF-`) within the first [PDF_HEADER_SEARCH_LIMIT] bytes —
	 * the lenient window the PDF specification permits before the header.
	 *
	 * This is a structural plausibility check, not a full parse: it confirms the input is a PDF, not
	 * that its body is well-formed. A header-bearing but otherwise broken document is left for DSS to
	 * reject, and [isDamaged] then tells it by.
	 */
	fun looksLikePdf(bytes: ByteArray): Boolean {
		val header = PDF_HEADER.toByteArray(Charsets.US_ASCII)
		if (bytes.size < header.size) return false
		val lastStart = minOf(bytes.size - header.size, PDF_HEADER_SEARCH_LIMIT)
		return (0..lastStart).any { start -> header.indices.all { bytes[start + it] == header[it] } }
	}

	/**
	 * Whether something else comes before the PDF header that [looksLikePdf] finds in [bytes]. PDFBox opens such a
	 * document, but DSS takes only what starts with the header for a PDF, and so neither signs nor extends it.
	 */
	fun hasBytesBeforeHeader(bytes: ByteArray): Boolean = looksLikePdf(bytes) && !startsWithPdfHeader(bytes)

	/**
	 * Whether [exception], with which the validation of the document [bytes] ended, is the document's
	 * own fault: it is not a PDF, or it is a PDF that cannot be read, being damaged or needing a
	 * password.
	 *
	 * [validatorFor] throws `UnsupportedOperationException` for a document that does not start with
	 * the `%PDF-` header by which DSS knows a PDF, which takes in an empty one. DSS throws the same, and
	 * `IllegalInputException`, for other reasons too, such as a validator missing from the class path,
	 * so they count only when the document does not start with that header.
	 *
	 * A PDF that PDFBox cannot parse is told by [isDamaged].
	 *
	 * Everything else, and so every fault of OmniSign or of the machine it runs on, is not the
	 * document's.
	 */
	fun isUnreadable(exception: Throwable, bytes: ByteArray): Boolean = when {
		isEncrypted(exception) -> true
		startsWithPdfHeader(bytes) -> isDamaged(exception, bytes)
		else -> exception is UnsupportedOperationException || exception is IllegalInputException
	}

	/**
	 * Whether [exception], with which reading the document [bytes] ended, arose because PDFBox cannot
	 * parse them, as a PDF that was cut short, rather than from a fault of the machine.
	 *
	 * PDFBox throws an `IOException` for such a document, and DSS a `DSSException` caused by it, which is
	 * also what a disk without room for DSS's temporary files gives. Such a failure counts only when
	 * PDFBox cannot open [bytes] in memory either.
	 *
	 * It cannot open an encrypted document whose password it is not given either, so ask [isEncrypted]
	 * first.
	 */
	fun isDamaged(exception: Throwable, bytes: ByteArray): Boolean =
		hasInputOutputError(exception) && openingFailure(bytes) is IOException

	/**
	 * Whether the PDF [bytes] is damaged in such a way that it opens, but would lose something of what it has once
	 * signing or extending appends to it: pages, attachments, earlier signatures or its encryption. That is so when
	 * PDFBox misses something of it ([RepairedDocumentParser]), or drops something when it adds a signature
	 * ([TrialSignature]). Ask before anything is spent on such an operation, and [keepsAll] once it is done.
	 *
	 * It is `false` for a document that cannot be opened at all. The operation then fails, and [isEncrypted] and
	 * [isDamaged] tell why.
	 */
	fun losesObjectsInUpdate(bytes: ByteArray): Boolean = try {
		outline(bytes).losesObjectsInUpdate
	} catch (_: InvalidPasswordException) {
		false
	}

	/**
	 * Whether the PDF [bytes], which shows no signature, holds one all the same, because PDFBox misses something of it
	 * ([RepairedDocumentParser]). The value of a signature is never packed, so its text tells that there is one.
	 *
	 * @throws InvalidPasswordException when the document needs a password to be opened.
	 */
	fun hidesSignature(bytes: ByteArray): Boolean {
		val text = PdfText(bytes)
		return (0 until text.size).any { text.has(BYTE_RANGE, it) } &&
			shownOutline(bytes, unlistedObjectsIn(bytes)).losesObjectsInUpdate
	}

	/**
	 * What one reading of the PDF [bytes] tells of it before anything is spent on an operation: what
	 * [losesObjectsInUpdate] does, whether it is signed, and whether it may forbid a signature. For a document that is
	 * too damaged to be opened, or encrypted for the holders of certificates, none of it is so.
	 *
	 * This counts towards the limits of the operation on computing time and memory, and throws what the operation
	 * would throw once it goes over one of them.
	 *
	 * @throws InvalidPasswordException when the document needs a password to be opened, with the message with which DSS
	 *   refuses such a document.
	 */
	internal fun outline(bytes: ByteArray): DocumentOutline {
		val unlisted = unlistedObjectsIn(bytes)
		val outline = shownOutline(bytes, unlisted)
		if (outline.losesObjectsInUpdate) return outline
		val signed = TrialSignature(bytes).signed() ?: return outline
		return outline.copy(losesObjectsInUpdate = !hasAllOf(bytes, signed, unlisted))
	}

	/**
	 * What reading the PDF [bytes] tells of it, whose [unlisted] objects are known, or nothing if it does not open.
	 *
	 * @throws InvalidPasswordException when it needs a password to be opened, as [outline] says.
	 */
	private fun shownOutline(bytes: ByteArray, unlisted: UnlistedObjects): DocumentOutline = try {
		RepairedDocumentParser(bytes, unlisted).outline()
	} catch (e: PdfBoxInvalidPasswordException) {
		throw InvalidPasswordException("Encrypted document : ${e.message}")
	} catch (_: IOException) {
		DocumentOutline(losesObjectsInUpdate = false, isSigned = false, mayForbidSignature = false)
	}

	/**
	 * Whether [changed], which signing or extending has made of the PDF [original] by appending to it, opens and still
	 * has all that the original has ([UpdateComparison]). DSS writes such a document without reading it back, so ask
	 * this before one is handed out or takes the place of the original, whatever [losesObjectsInUpdate] has said.
	 *
	 * This counts towards the limits of the operation, as [outline] does.
	 */
	fun keepsAll(original: ByteArray, changed: ByteArray): Boolean {
		if (Arrays.mismatch(original, changed) in original.indices) return false
		val unlisted = unlistedObjectsIn(original)
		UnpackingBudget.current?.countObjects(InMemoryDocument(changed))
		return hasAllOf(original, changed, unlisted)
	}

	/** Whether [changed] opens and has all of [original], whose [unlisted] objects are known ([UpdateComparison]). */
	private fun hasAllOf(original: ByteArray, changed: ByteArray, unlisted: UnlistedObjects): Boolean = try {
		PDFParser(WorkCheckingBytes(original)).parse().use { before ->
			PDFParser(WorkCheckingBytes(changed)).parse().use { after ->
				UpdateComparison(before.document, after.document, unlisted.found).keepsAll()
			}
		}
	} catch (_: IOException) {
		false
	}

	/** The objects that the PDF [bytes] refers to, but that no cross-reference lists ([CountingParser]). */
	private fun unlistedObjectsIn(bytes: ByteArray): UnlistedObjects =
		UnpackingBudget.current?.countObjects(InMemoryDocument(bytes))
			?: CountingParser(bytes, ObjectMeter(Long.MAX_VALUE)).count()

	/** Whether [exception], or any exception in its cause chain, is an `IOException`. */
	private fun hasInputOutputError(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }.any { it is IOException }

	/** Whether [bytes] start with `%PDF-`, as DSS wants a PDF to, unlike [looksLikePdf]. */
	private fun startsWithPdfHeader(bytes: ByteArray): Boolean =
		bytes.decodeToString(0, minOf(bytes.size, PDF_HEADER.length)) == PDF_HEADER

	/**
	 * What PDFBox ends with when it parses the PDF [bytes] without a file to work in, so that only they can fail it, or
	 * `null` when it can parse them.
	 */
	private fun openingFailure(bytes: ByteArray): Throwable? =
		reading(bytes) { Loader.loadPDF(it).close() }.exceptionOrNull()

	/**
	 * What [read] makes of the PDF [bytes], which an operation has failed on. This counts towards the limits of that
	 * operation on computing time and memory. Once it goes over one of them, that decides how the operation ends,
	 * whatever is returned here.
	 */
	private fun <T> reading(bytes: ByteArray, read: (RandomAccessRead) -> T): Result<T> =
		runCatching {
			UnpackingBudget.current?.countObjects(InMemoryDocument(bytes))
			read(WorkCheckingBytes(bytes))
		}

	/**
	 * Whether the PDF [bytes] names another security handler for its encryption than the one for passwords,
	 * as one encrypted for the holders of certificates does.
	 */
	private fun isEncryptedWithoutPassword(bytes: ByteArray): Boolean =
		reading(bytes) { EncryptionHandlerReader(it).read() }.getOrNull()
			.let { it != null && it != StandardSecurityHandler.FILTER }

	/** Reads which security handler the PDF in [source] names for its encryption, whether or not it can be decrypted. */
	private class EncryptionHandlerReader(source: RandomAccessRead) : PDFParser(source) {
		private var handler: String? = null

		/** The name of the security handler, or `null` when the PDF is not encrypted or its trailer cannot be read. */
		fun read(): String? {
			runCatching { parse().close() }
			return handler
		}

		override fun initialParse() {
			try {
				super.initialParse()
			} finally {
				handler = document?.encryptionDictionary?.getNameAsString(COSName.FILTER)
			}
		}
	}

	companion object {
		/** The header every PDF starts with. */
		private const val PDF_HEADER = "%PDF-"

		/** What says in the value of a signature which bytes of the file it covers. */
		private const val BYTE_RANGE = "/ByteRange"

		/** The PDF specification allows the `%PDF-` header anywhere within the first 1 KB of the file. */
		private const val PDF_HEADER_SEARCH_LIMIT = 1024
	}
}
