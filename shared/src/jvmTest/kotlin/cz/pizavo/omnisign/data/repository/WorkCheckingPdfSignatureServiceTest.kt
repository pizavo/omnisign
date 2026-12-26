package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.HandwrittenPdf
import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.validation.ByteRange
import eu.europa.esig.dss.pades.validation.PAdESSignature
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pades.validation.timestamp.PdfTimestampToken
import eu.europa.esig.dss.pdf.PdfCMSRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import eu.europa.esig.dss.pdf.modifications.PdfModificationDetection
import eu.europa.esig.dss.pdf.modifications.PdfObjectModificationsFinder
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingPdfSignatureService] has the objects of every state of a document counted before it is
 * opened, that it sees whether there is time for the document before it looks for a signer, and what it says of a
 * signature and of a document timestamp whose state it cannot compare with the document, or cannot even read.
 */
class WorkCheckingPdfSignatureServiceTest : FunSpec({

	/** A document of [pages] pages. */
	fun document(pages: Int): ByteArray = HandwrittenPdf(
		2 to "<</Type/Pages/Kids[${"3 0 R ".repeat(pages)}]/Count $pages>>", 3 to "<</Type/Page/MediaBox[0 0 9 9]>>",
	).plain()

	/** A revision of the given kind that covers all of [signed], and what is found out of it. */
	fun <T : PdfCMSRevision> covering(signed: ByteArray, revision: T): T = revision.also {
		var found: PdfModificationDetection? = null
		every { it.byteRange } returns ByteRange(intArrayOf(0, 10, 12, signed.size - 12))
		every { it.modificationDetection } answers { found }
		every { it.modificationDetection = any() } answers { found = firstArg() }
	}

	/** A signature with [id] by a known signer, which covers [signed] and has these document [timestamps] after it. */
	fun signature(id: String, signed: ByteArray, timestamps: List<TimestampToken> = emptyList()) =
		mockk<PAdESSignature> {
			val revision = covering(signed, mockk<PdfSignatureRevision>())
			every { this@mockk.id } returns id
			every { pdfRevision } returns revision
			every { documentTimestamps } returns timestamps
			every { candidatesForSigningCertificate.theBestCandidate.certificateToken } returns mockk()
		}

	/** A document timestamp with [id] that covers [signed]. */
	fun timestamp(id: String, signed: ByteArray) = mockk<PdfTimestampToken> {
		val revision = covering(signed, mockk<PdfDocTimestampRevision>())
		every { dssIdAsString } returns id
		every { pdfRevision } returns revision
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
					isTooMuch to { service.analyzePdfModifications(last, listOf(signature("S", signed)), null) },
					isTooMuch to { service.messageDigest(InMemoryDocument(signed), PAdESSignatureParameters()) },
				).forEachIndexed { index, (isRefused, work) ->
					val budget = UnpackingBudget(limits)
					budget.during { runCatching(work) }
					withClue("$arrays, $index") { budget.exceeded shouldBe isRefused }
				}
			}
		}
	}

	test("no signer is looked for in a document that takes too long to check") {
		val document = InMemoryDocument(CostlyDocuments().strangers(count = 600, timestamps = 0))
		val service = WorkCheckingPdfObjectFactory().newPAdESSignatureService()
		mockkStatic(List<PdfRevision>::withoutDataOfUnknownSigners)
		try {
			shouldThrow<DocumentTooCostlyError> {
				DocumentWork(DocumentWorkLimits(5.milliseconds), WorkClock())
					.run { service.getRevisions(document, null) }
			}
			verify(exactly = 0) { any<List<PdfRevision>>().withoutDataOfUnknownSigners() }

			DocumentWork(DocumentWorkLimits(1.seconds), WorkClock()).run { service.getRevisions(document, null) }
			verify(exactly = 1) { any<List<PdfRevision>>().withoutDataOfUnknownSigners() }
		} finally {
			unmockkStatic(List<PdfRevision>::withoutDataOfUnknownSigners)
		}
	}

	/** The pages that count as added or taken away, or `null` where there was no comparison. */
	fun PdfCMSRevision.pages(): List<Int>? = modificationDetection?.pageDifferences?.map { it.page }

	/** A service with [comparison] that never gets as far as to compare two states. */
	fun failing(comparison: PageComparison) = WorkCheckingPdfObjectFactory().apply {
		setPdfDifferencesFinder(comparison)
		setPdfObjectModificationsFinder(PdfObjectModificationsFinder { _, _ -> error("not comparable") })
	}.newPAdESSignatureService() as WorkCheckingPdfSignatureService

	test("all pages of a state count as changed when it cannot be compared, and one when it cannot be read") {
		val comparison = PageComparison()
		listOf(document(3) to listOf(1, 2, 3), "%PDF-1.7 and nothing else".encodeToByteArray() to listOf(1))
			.forEachIndexed { index, (signed, pages) ->
				val timestamp = timestamp("T$index", signed)
				val alone = timestamp("A$index", signed)
				val signature = signature("S$index", signed, listOf(timestamp))
				val document = InMemoryDocument(signed + document(2))

				withClue(pages) {
					failing(comparison).run {
						analyzePdfModifications(document, listOf(signature), null)
						analyzeTimestampPdfModifications(document, listOf(alone, mockk<TimestampToken>()), null)
					}
					listOf(signature.pdfRevision, timestamp.pdfRevision, alone.pdfRevision).forEach {
						it.pages()!! shouldContainExactly pages
						it.modificationDetection.visualDifferences.shouldBeEmpty()
					}
				}
			}
		comparison.uncompared shouldBe setOf("S0", "T0", "A0", "S1", "T1", "A1")
	}

	test("a state after which nothing follows is left without a result") {
		val comparison = PageComparison()
		val signature = signature("S", document(2))

		failing(comparison).analyzePdfModifications(InMemoryDocument(document(2)), listOf(signature), null)

		signature.pdfRevision.pages().shouldBeNull()
		comparison.uncompared.shouldBeEmpty()
	}
})
