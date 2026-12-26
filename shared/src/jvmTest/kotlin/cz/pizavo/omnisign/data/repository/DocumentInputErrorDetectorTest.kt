package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.DocumentOutline
import cz.pizavo.omnisign.data.pdf.HandwrittenPdf
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.exception.InvalidPasswordException
import eu.europa.esig.dss.pades.exception.ProtectedDocumentException
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import eu.europa.esig.dss.spi.exception.IllegalInputException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.ProtectionPolicy
import org.apache.pdfbox.pdmodel.encryption.PublicKeyProtectionPolicy
import org.apache.pdfbox.pdmodel.encryption.PublicKeyRecipient
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration

/**
 * Verifies [DocumentInputErrorDetector] recognises encrypted/protected, locked and malformed input
 * documents — directly and when wrapped in a cause chain — and leaves unrelated failures alone.
 * A failed validation is the document's fault only when the document bears it out: the same
 * exceptions over a sound PDF are not.
 */
class DocumentInputErrorDetectorTest : FunSpec({

	val detector = DocumentInputErrorDetector()

	val soundPdf = PDDocument().use { document ->
		document.addPage(PDPage())
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}
	val damagedPdf = "%PDF-1.7\nno body".encodeToByteArray()
	val text = "just some text, not a pdf".encodeToByteArray()

	/** A one-page PDF encrypted under [policy]. */
	fun encrypted(policy: ProtectionPolicy): ByteArray = PDDocument().use { document ->
		document.addPage(PDPage())
		document.protect(policy)
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	val forPassword = encrypted(StandardProtectionPolicy("owner", "user", AccessPermission()))
	val forCertificate = encrypted(
		PublicKeyProtectionPolicy().apply {
			addRecipient(
				PublicKeyRecipient().apply {
					x509 = LoopbackPki().use { it.root("Recipient").certificate }
					permission = AccessPermission()
				},
			)
		},
	)

	/** What PDFBox throws when it opens [bytes] without a password, or `null` when it can. */
	fun openingFailure(bytes: ByteArray): Throwable? =
		runCatching { Loader.loadPDF(bytes).close() }.exceptionOrNull()

	test("flags a ProtectedDocumentException as encrypted") {
		detector.isEncrypted(ProtectedDocumentException("the document is encrypted")).shouldBeTrue()
	}

	test("flags an InvalidPasswordException as encrypted") {
		detector.isEncrypted(InvalidPasswordException("wrong password")).shouldBeTrue()
	}

	test("flags the exception PDFBox itself throws for a PDF that needs a password as encrypted") {
		val failure = openingFailure(forPassword).shouldNotBeNull()

		detector.isEncrypted(failure).shouldBeTrue()
		detector.isEncrypted(IllegalStateException("inspection failed", failure)).shouldBeTrue()
		detector.isEncrypted(openingFailure(damagedPdf).shouldNotBeNull()).shouldBeFalse()
	}

	test("flags a PDF encrypted for a certificate as encrypted, which only the document tells from a damaged one") {
		val failure = openingFailure(forCertificate).shouldNotBeNull()

		detector.isEncrypted(failure).shouldBeFalse()
		detector.isEncrypted(failure, forCertificate).shouldBeTrue()
		detector.isEncrypted(DSSException("cannot be read", failure), forCertificate).shouldBeTrue()
		detector.isEncrypted(IllegalStateException("no trust store"), forCertificate).shouldBeFalse()
	}

	test("flags no other document as encrypted for an I/O error, be it sound, damaged, no PDF or under a password") {
		listOf(soundPdf, damagedPdf, text, ByteArray(0), forPassword).forEach { bytes ->
			detector.isEncrypted(IOException("disk full"), bytes).shouldBeFalse()
		}
		detector.isEncrypted(openingFailure(forPassword).shouldNotBeNull(), forPassword).shouldBeTrue()
	}

	test("flags an encrypted-document exception wrapped in a cause chain") {
		val wrapped = RuntimeException("extend failed", ProtectedDocumentException("protected"))
		detector.isEncrypted(wrapped).shouldBeTrue()
	}

	test("does not flag a non-encryption failure as encrypted") {
		detector.isEncrypted(IllegalInputException("not a pdf")).shouldBeFalse()
		detector.isEncrypted(IOException("disk full")).shouldBeFalse()
	}

	test("does not flag a signature restriction as encrypted, though it is a ProtectedDocumentException") {
		detector.isEncrypted(SignatureRestrictionException("DocMDP dictionary")).shouldBeFalse()
		detector.isEncrypted(RuntimeException("signing failed", SignatureRestrictionException("DocMDP dictionary")))
			.shouldBeFalse()
	}

	test("flags a signature restriction as locked, directly and wrapped in a cause chain") {
		detector.isLocked(SignatureRestrictionException("DocMDP dictionary")).shouldBeTrue()
		detector.isLocked(RuntimeException("signing failed", SignatureRestrictionException("Lock dictionary")))
			.shouldBeTrue()
	}

	test("does not flag encryption or an unrelated failure as locked") {
		detector.isLocked(ProtectedDocumentException("the document is encrypted")).shouldBeFalse()
		detector.isLocked(InvalidPasswordException("wrong password")).shouldBeFalse()
		detector.isLocked(IOException("disk full")).shouldBeFalse()
	}

	test("a document DSS has no validator for, or takes for XML or CMS in vain, is unreadable when it is no PDF") {
		listOf(text, ByteArray(0), "%PDF".encodeToByteArray(), " %PDF-1.7".encodeToByteArray()).forEach { bytes ->
			detector.isUnreadable(UnsupportedOperationException("Document format not recognized/handled"), bytes)
				.shouldBeTrue()
			detector.isUnreadable(IllegalInputException("An XML file is expected"), bytes).shouldBeTrue()
		}
	}

	test("the same exceptions over a document that starts as a PDF are not the document's fault") {
		listOf(soundPdf, damagedPdf, "%PDF-".encodeToByteArray()).forEach { bytes ->
			detector.isUnreadable(UnsupportedOperationException("Document format not recognized/handled"), bytes)
				.shouldBeFalse()
			detector.isUnreadable(IllegalInputException("Not supported document"), bytes).shouldBeFalse()
		}
	}

	test("a PDF that PDFBox cannot parse is unreadable, and one it can parse is not, whatever the I/O error") {
		val failure = DSSException("not PDF compatible", IOException("Missing root object specification in trailer."))

		detector.isUnreadable(failure, damagedPdf).shouldBeTrue()
		detector.isUnreadable(failure, soundPdf).shouldBeFalse()
		detector.isUnreadable(DSSException("temporary file", IOException("disk full")), soundPdf).shouldBeFalse()
	}

	test("a document PDFBox cannot open is damaged, wherever its header is, by an I/O error alone") {
		listOf(damagedPdf, "junk\n".encodeToByteArray() + damagedPdf, text, ByteArray(0)).forEach { bytes ->
			val failure = openingFailure(bytes).shouldNotBeNull()

			detector.isDamaged(failure, bytes).shouldBeTrue()
			detector.isDamaged(DSSException("not PDF compatible", failure), bytes).shouldBeTrue()
			detector.isDamaged(IllegalStateException("no trust store"), bytes).shouldBeFalse()
		}
	}

	test("a document PDFBox can open is not damaged, so an I/O error over it is the machine's") {
		listOf(soundPdf, "junk\n".encodeToByteArray() + soundPdf).forEach { bytes ->
			detector.isDamaged(IOException("disk full"), bytes).shouldBeFalse()
		}
	}

	test("a document that would lose its packed objects to an update is told from one that would not") {
		val cutShort = soundPdf.copyOf(soundPdf.toString(Charsets.ISO_8859_1).lastIndexOf("startxref"))

		detector.losesObjectsInUpdate(cutShort).shouldBeTrue()
		detector.losesObjectsInUpdate(soundPdf).shouldBeFalse()
	}

	test("a signature that a document does not show is told from the mere word for one") {
		val signed = HandwrittenPdf(
			3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/X 5 0 R>>", 5 to "<</ByteRange[0 1 2 3]/Contents<00>>>",
		).plain()
		val cutShort = signed.copyOf(signed.toString(Charsets.ISO_8859_1).lastIndexOf("endobj"))

		detector.hidesSignature(signed).shouldBeFalse()
		detector.hidesSignature(cutShort).shouldBeTrue()
		detector.hidesSignature(soundPdf.copyOf(soundPdf.size - 40)).shouldBeFalse()
	}

	test("a document that cannot be opened loses nothing to an update, as opening it fails first") {
		listOf(damagedPdf, text, ByteArray(0), forPassword, forCertificate).forEach { bytes ->
			detector.losesObjectsInUpdate(bytes).shouldBeFalse()
		}
	}

	test("a document that needs a password has no outline, and what is thrown says so as DSS does") {
		val reason = shouldThrow<InvalidPasswordException> { PdfBoxDocumentReader(InMemoryDocument(forPassword)) }

		shouldThrow<InvalidPasswordException> { detector.outline(forPassword) }.message shouldBe reason.message
		listOf(damagedPdf, text, forCertificate).forEach { bytes ->
			detector.outline(bytes) shouldBe
				DocumentOutline(losesObjectsInUpdate = false, isSigned = false, mayForbidSignature = false)
		}
	}

	test("looking whether a document loses objects takes from the limits of its operation") {
		val long = "%PDF-1.7\n${"no body ".repeat(2_000)}".encodeToByteArray()
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { detector.losesObjectsInUpdate(long) }
		}
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 100))
		runCatching { budget.during { detector.losesObjectsInUpdate(soundPdf) } }
		budget.exceeded.shouldBeTrue()
	}

	/** [document] with an update to its catalog at its end. */
	fun updated(document: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
		Loader.loadPDF(document).use {
			it.documentCatalog.language = "en"
			it.documentCatalog.cosObject.isNeedToBeUpdated = true
			it.saveIncremental(out)
		}
	}.toByteArray()

	test("a document keeps all it has when something is only added to it, and it still opens") {
		val cutShort = soundPdf.copyOf(soundPdf.toString(Charsets.ISO_8859_1).lastIndexOf("startxref"))

		detector.keepsAll(soundPdf, updated(soundPdf)).shouldBeTrue()
		detector.keepsAll(cutShort, updated(cutShort)).shouldBeFalse()
		detector.keepsAll(soundPdf, soundPdf.copyOf(soundPdf.size - 7)).shouldBeFalse()
		listOf(0, 8).forEach { place ->
			detector.keepsAll(soundPdf, updated(soundPdf).also { it[place] = 'x'.code.toByte() }).shouldBeFalse()
		}
		listOf(damagedPdf, text, ByteArray(0), forPassword, forCertificate).forEach { bytes ->
			detector.keepsAll(bytes, bytes).shouldBeFalse()
		}
	}

	test("an object that no cross-reference lists counts in an operation and outside of one") {
		val lacking = HandwrittenPdf(3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/X 5 0 R>>", 5 to "<</T(a)>>")
			.plain(unlisted = setOf(5))
		val taken = HandwrittenPdf.rewritten(
			lacking + "5 0 obj\n<</T(b)>>\nendobj\n".encodeToByteArray(), forgotten = emptySet(),
		)
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))

		detector.losesObjectsInUpdate(lacking).shouldBeTrue()
		detector.keepsAll(lacking, taken).shouldBeFalse()
		budget.during { detector.losesObjectsInUpdate(lacking) }.shouldBeTrue()
		budget.during { detector.keepsAll(lacking, taken) }.shouldBeFalse()
	}

	test("looking whether a document keeps all takes from the limits of its operation") {
		val long = PDDocument().use { document ->
			repeat(500) { document.addPage(PDPage()) }
			ByteArrayOutputStream().also { document.save(it) }.toByteArray()
		}
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { detector.keepsAll(long, updated(long)) }
		}
		val counted = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))
		counted.during { detector.keepsAll(soundPdf, updated(soundPdf)) }.shouldBeTrue()
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 100))
		runCatching { budget.during { detector.keepsAll(soundPdf, updated(soundPdf)) } }
		budget.exceeded.shouldBeTrue()
	}

	test("looking at a document again takes computing time from the limit of its operation") {
		val long = "%PDF-1.7\n${"no body ".repeat(2_000)}".encodeToByteArray()

		detector.isDamaged(IOException("cannot be read"), long).shouldBeTrue()
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run {
				detector.isDamaged(IOException("cannot be read"), long)
			}
		}
	}

	test("a document whose objects take too much memory is not read again") {
		val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 100))

		budget.during { detector.isDamaged(IOException("cannot be read"), soundPdf) }.shouldBeFalse()
		budget.exceeded.shouldBeTrue()
	}

	test("a PDF that needs a password is unreadable") {
		detector.isUnreadable(InvalidPasswordException("the password is incorrect"), soundPdf).shouldBeTrue()
	}

	test("a failure of any other kind is not the document's fault, even over a document that is no PDF") {
		listOf(text, damagedPdf, soundPdf).forEach { bytes ->
			detector.isUnreadable(IllegalStateException("no trust store"), bytes).shouldBeFalse()
			detector.isUnreadable(DSSException("no certificate source"), bytes).shouldBeFalse()
		}
		detector.isUnreadable(IOException("disk full"), text).shouldBeFalse()
	}

	test("looksLikePdf accepts a document whose %PDF- header is at the start") {
		detector.looksLikePdf("%PDF-1.7\nbody".encodeToByteArray()).shouldBeTrue()
	}

	test("looksLikePdf accepts input that is the %PDF- header alone") {
		detector.looksLikePdf("%PDF-".encodeToByteArray()).shouldBeTrue()
	}

	test("looksLikePdf accepts a header within the first kilobyte") {
		val padded = ByteArray(500) { ' '.code.toByte() } + "%PDF-1.4".encodeToByteArray()
		detector.looksLikePdf(padded).shouldBeTrue()
	}

	test("looksLikePdf rejects input with no PDF header") {
		detector.looksLikePdf("just some text, not a pdf".encodeToByteArray()).shouldBeFalse()
		detector.looksLikePdf(ByteArray(0)).shouldBeFalse()
	}

	test("hasBytesBeforeHeader tells a PDF that something else comes before in its file") {
		val pdf = "%PDF-1.7\nbody".encodeToByteArray()
		val mark = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

		listOf(mark, "\n".encodeToByteArray(), ByteArray(1_000)).forEach { before ->
			detector.hasBytesBeforeHeader(before + pdf).shouldBeTrue()
		}
		listOf(pdf, "%PDF-".encodeToByteArray(), "no pdf".encodeToByteArray(), ByteArray(0), ByteArray(2_000) + pdf)
			.forEach { detector.hasBytesBeforeHeader(it).shouldBeFalse() }
	}
})
