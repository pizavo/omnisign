package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pdf.modifications.DefaultPdfObjectModificationsFinder
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that DSS tells of another file with an [ObjectChangesFilter], wherever it is, and still not of the flags
 * that programs change when they sign a document.
 */
class ObjectChangesFilterTest : FunSpec({

	/** A document with [entries] in its catalog and with an annotation that has the flags [flags]. */
	fun document(entries: String, flags: String = "/F 4") = HandwrittenPdf(
		1 to "<</Type/Catalog/Pages 2 0 R$entries>>", 2 to "<</Type/Pages/Kids[3 0 R]/Count 1>>",
		3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Annots[4 0 R]>>",
		4 to "<</Type/Annot/Subtype/Text/Rect[1 1 2 2]$flags>>",
	).plain()

	/** How many changes between [signed] and [final] DSS has no explanation for. */
	fun undefined(signed: ByteArray, final: ByteArray, filter: ObjectChangesFilter? = ObjectChangesFilter()): Int =
		PdfBoxDocumentReader(InMemoryDocument(signed)).use { before ->
			PdfBoxDocumentReader(InMemoryDocument(final)).use { now ->
				DefaultPdfObjectModificationsFinder().apply { filter?.let { pdfObjectModificationsFilter = it } }
					.find(before, now).undefinedChanges.size
			}
		}

	test("the file of an action is told of when it is another one, in each place and in each way it can be written") {
		listOf(
			"/OpenAction<</S/Launch/F" to ">>", "/AA<</WC<</S/SubmitForm/F" to ">>>>",
			"/Outlines<</First<</A<</S/Launch/F" to ">>>>>>",
		).forEach { (before, after) ->
			listOf("(b.exe)", "<</F(b.exe)>>", "<</F(a.pdf)/UF(b.exe)>>", "[1]", " 5", "").forEach { file ->
				withClue(before + file) {
					val signed = document("$before(a.pdf)$after")
					val final = document(before.removeSuffix(if (file.isEmpty()) "/F" else "") + file + after)

					undefined(signed, final) shouldBe 1
					undefined(final, signed) shouldBe 1
					undefined(signed, final, filter = null) shouldBe 0
				}
			}
			undefined(document("$before(a.pdf)$after"), document("$before(a.pdf)$after")) shouldBe 0
		}
	}

	test("other flags of an annotation are none, and neither are flags that were added or taken away") {
		undefined(document("", "/F 4"), document("", "/F 132")) shouldBe 0
		undefined(document("", ""), document("", "/F 132")) shouldBe 0
		undefined(document("", "/F 132"), document("", "")) shouldBe 0
	}
})
