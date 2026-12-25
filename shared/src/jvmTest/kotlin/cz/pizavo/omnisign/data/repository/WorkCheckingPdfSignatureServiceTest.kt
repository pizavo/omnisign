package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.HandwrittenPdf
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.validation.ByteRange
import eu.europa.esig.dss.pades.validation.PAdESSignature
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies that a [WorkCheckingPdfSignatureService] has the objects of every state of a document counted before it is
 * opened.
 */
class WorkCheckingPdfSignatureServiceTest : FunSpec({

	/** A signature that covers [signed], which has no document timestamps after it. */
	fun signature(signed: ByteArray) = mockk<PAdESSignature> {
		val revision = mockk<PdfSignatureRevision>(relaxed = true)
		every { revision.byteRange } returns ByteRange(intArrayOf(0, 10, 12, signed.size - 12))
		every { pdfRevision } returns revision
		every { documentTimestamps } returns emptyList()
	}

	test("the objects of every state count, also those the last state does not name and those of one to be signed") {
		val limits = UnpackingLimits(stream = 100_000, together = 100_000, objects = 50_000)

		assertSoftly {
			mapOf(100 to false, 1_000 to true).forEach { (arrays, isTooMuch) ->
				val signed = HandwrittenPdf(5 to "[" + "[]".repeat(arrays) + "]").plain()
				val last = InMemoryDocument(HandwrittenPdf.rewritten(signed, forgotten = setOf(5)))
				val service = WorkCheckingPdfObjectFactory().newPAdESSignatureService()

				listOf<Pair<Boolean, () -> Unit>>(
					false to { service.getRevisions(last, null) },
					isTooMuch to { service.analyzePdfModifications(last, listOf(signature(signed)), null) },
					isTooMuch to { service.messageDigest(InMemoryDocument(signed), PAdESSignatureParameters()) },
				).forEachIndexed { index, (isRefused, work) ->
					val budget = UnpackingBudget(limits)
					budget.during { runCatching(work) }
					withClue("$arrays, $index") { budget.exceeded shouldBe isRefused }
				}
			}
		}
	}
})
