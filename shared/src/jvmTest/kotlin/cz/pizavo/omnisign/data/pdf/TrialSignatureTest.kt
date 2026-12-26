package cz.pizavo.omnisign.data.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream

/** Verifies that [TrialSignature] adds to a document what PDFBox adds for a signature, and only in memory. */
class TrialSignatureTest : FunSpec({

	test("a trial signature is an update with a field for a signature, which leaves the document before it as it is") {
		val document = PDDocument().use { pdf ->
			repeat(2) { pdf.addPage(PDPage()) }
			ByteArrayOutputStream().also { pdf.save(it) }.toByteArray()
		}

		val signed = TrialSignature(document).signed().shouldNotBeNull()

		signed.copyOf(document.size) shouldBe document
		Loader.loadPDF(signed).use { pdf ->
			pdf.numberOfPages shouldBe 2
			pdf.signatureFields shouldHaveSize 1
			pdf.documentCatalog.acroForm.isSignaturesExist shouldBe true
		}
	}

	test("a document that PDFBox cannot read gets no trial signature") {
		TrialSignature("%PDF-1.7 and nothing more".encodeToByteArray()).signed().shouldBeNull()
	}
})
