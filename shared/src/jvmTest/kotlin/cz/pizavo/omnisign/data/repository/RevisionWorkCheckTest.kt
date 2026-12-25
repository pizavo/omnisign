package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.CostlyDocuments.Place
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Verifies how long [RevisionWorkCheck] expects DSS to take for the timestamps of a document and the references in
 * them, wherever they lie, and that it refuses a document when that is too long.
 *
 * What the documents hold besides what a test is about, such as the certificates of the signature and of the
 * timestamps, takes some time as well. So an estimate may differ from the time expected by a tenth.
 */
class RevisionWorkCheckTest : FunSpec({

	val costly = CostlyDocuments()

	/** The revisions of [document] as DSS reads them, the newest first. */
	fun revisions(document: ByteArray): List<PdfRevision> =
		PdfBoxNativeObjectFactory().newPAdESSignatureService().getRevisions(InMemoryDocument(document), null)

	/** What the check says of [document], which may take for ever. */
	fun timeFor(document: ByteArray): Duration =
		RevisionWorkCheck(DocumentWork(DocumentWorkLimits(Duration.INFINITE))).apply { check(revisions(document)) }.time

	/** Expect this to be [expected], or up to a tenth more or less. */
	infix fun Duration.shouldBeAbout(expected: Duration) =
		withClue("$this instead of about $expected") { (this in expected * 0.9..expected * 1.1) shouldBe true }

	test("what honest documents hold takes next to no time") {
		mapOf(
			"a signature" to costly.signed,
			"five timestamps" to costly.timestamps(5),
			"three timestamps of the signature" to costly.signatureTimestamps(3),
			"three signers, for the archive" to costly.archived(3, 10),
			"complete references" to costly.completeReferences(List(10) { CostlyDocuments.nameOf(20) }),
		).forEach { (name, document) -> withClue(name) { timeFor(document) shouldBeLessThan 5.milliseconds } }
	}

	test("each thing in a dictionary is compared with all that came before, for the document and each signature") {
		timeFor(costly.strangers(300, timestamps = 0)) shouldBeAbout (2 * 6 * 300 * 600).nanoseconds
		timeFor(costly.strangers(600, timestamps = 0)) shouldBeAbout (2 * 6 * 600 * 1_200).nanoseconds
	}

	test("each document timestamp compares all that came before, for itself and for each timestamp before it") {
		val comparisons = 300 * 300
		val dictionary = 2 * comparisons

		listOf(1 to 1, 2 to 1 + 2, 3 to 1 + 2 + 3, 5 to 1 + 2 + 3 + 4 + 5).forEach { (timestamps, times) ->
			withClue("$timestamps timestamps") {
				timeFor(costly.strangers(300, timestamps)) shouldBeAbout
					(2 * 6 * (dictionary + times * comparisons)).nanoseconds
			}
		}
	}

	/** How long it takes to compare a responder whose name has [parts] parts with one reference. */
	fun responder(parts: Int) = (400 + 16 * CostlyDocuments.nameOf(parts).encoded.size).nanoseconds

	test("a reference without a digest is compared with the name of each responder, wherever its timestamp lies") {
		Place.entries.forEach { place ->
			withClue(place) {
				timeFor(costly.ocspReferences(100, parts = 50, place = place)) shouldBeAbout responder(50) * 4 * 100
				timeFor(costly.ocspReferences(200, parts = 50, place = place)) shouldBeAbout responder(50) * 4 * 200
				timeFor(costly.ocspReferences(100, parts = 100, place = place)) shouldBeAbout responder(100) * 4 * 100
			}
		}
		timeFor(costly.ocspReferences(100, parts = 50, length = 100)) shouldBeAbout responder(50) * 4 * 100
		timeFor(costly.ocspReferences(1_000, parts = 1)) shouldBeAbout responder(1) * 4 * 1_000
	}

	test("each later document timestamp looks for all references again") {
		listOf(1, 3).forEach { later ->
			withClue("$later later timestamps") {
				timeFor(costly.ocspReferences(100, parts = 50, later = later)) shouldBeAbout
					responder(50) * 4 * 100 * (1 + later)
			}
		}
	}

	test("a reference by its digest is compared with all revocation data and the dictionary that each stands in") {
		val lists = 50
		/** What [references] take with [dictionaries], and how often each list is looked at besides. */
		fun expected(references: Int, dictionaries: Int) =
			(2 * (2 * references + 4) * lists * (400 + 20 * dictionaries)).nanoseconds

		timeFor(costly.listReferences(100, lists)) shouldBeAbout expected(100, dictionaries = 0)
		timeFor(costly.listReferences(200, lists)) shouldBeAbout expected(200, dictionaries = 0)
		timeFor(costly.listReferences(100, lists, dictionaries = 40)) shouldBeAbout expected(100, dictionaries = 40)
	}

	test("revocation data that the signature holds itself counts as well") {
		timeFor(costly.listReferences(100, lists = 50, inSignature = true)) shouldBeAbout
			((2 * 100 + 4) * 50 * 400).nanoseconds
	}

	test("a signature's own references to certificates are compared with all certificates") {
		val without = timeFor(costly.certificateReferences(0, parts = 1, others = 100))

		timeFor(costly.certificateReferences(200, parts = 1, others = 100)) - without shouldBeAbout
			(4 * 200 * 103 * 60).nanoseconds
	}

	test("a reference is looked for in each dictionary among the revocation data of all of them") {
		val references = 200
		val lists = 200

		listOf(1, 3, 20).forEach { dictionaries ->
			/** How long it takes to look for one reference while there are [held] dictionaries, the newest twice. */
			fun search(held: Int) = lists * (400 + 15 * (held + 1L))
			val later = (1..dictionaries).sumOf { 2 * references * search(1 + it) }
			val report = (2 * references + 4) * search(1 + dictionaries)
			val comparisons = 2 * 6L * (references + lists) * (references + lists) * (1..dictionaries).sum()

			withClue("$dictionaries more dictionaries") {
				timeFor(costly.forgottenReferences(references, lists, dictionaries)) shouldBeAbout
					(later + report + comparisons).nanoseconds
			}
		}
	}

	test("each timestamp that covers a signature lists again what names the signer's certificate") {
		val names = 2_000
		val comparisons = 6L * names * names

		listOf(3 to 0, 0 to 1, 0 to 3, 2 to 2).forEach { (timestamps, later) ->
			withClue("$timestamps timestamps of the signature, $later of the document") {
				timeFor(costly.signerReferences(names, timestamps = timestamps, later = later)) shouldBeAbout
					(comparisons * timestamps / 2 + 2 * comparisons * (1..later).sumOf { timestamps + it }).nanoseconds
			}
		}
	}

	test("what names the signer's certificate is looked for among all certificates at each document timestamp") {
		val names = 100
		val certificates = 600
		val timestamps = 2
		val without = timeFor(costly.signerReferences(0, certificates, later = timestamps))

		timeFor(costly.signerReferences(names, certificates, later = timestamps)) - without shouldBeAbout (
			(2 * timestamps * 2 + 4) * names * certificates * 60L +
				2 * 6 * (1..timestamps).sum() *
				((names + certificates) * (names + certificates) - certificates * certificates.toLong())
			).nanoseconds
	}

	test("the references of a timestamp are compared with the certificates that it holds itself as well") {
		val references = 200
		val certificates = 200
		/** What each round of all references through all certificates takes, [rounds] times. */
		fun rounds(rounds: Int) = (rounds * references * certificates * 60L).nanoseconds

		timeFor(costly.timestampReferences(references, certificates, later = 0)) shouldBeAbout rounds(6)
		timeFor(costly.timestampReferences(references, certificates, later = 1)) shouldBeAbout
			rounds(6 + 2 * 2) + (2 * 6 * 2 * (references + certificates) * (references + certificates)).nanoseconds
	}

	test("the work ends before a document whose timestamps would take too long") {
		val document = revisions(costly.ocspReferences(100, parts = 100))
		val time = responder(100) * 4 * 100

		RevisionWorkCheck(DocumentWork(DocumentWorkLimits(time * 2), WorkClock())).check(document)
		shouldThrow<DocumentTooCostlyError> {
			RevisionWorkCheck(DocumentWork(DocumentWorkLimits(time / 2), WorkClock())).check(document)
		}
	}
})
