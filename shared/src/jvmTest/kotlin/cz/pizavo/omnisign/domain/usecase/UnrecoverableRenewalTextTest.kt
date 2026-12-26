package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

/**
 * Verifies that what is said of a document nothing can be done for names the signers it concerns, so that a reader of
 * a report on a document with several signatures knows whom to ask and what is lost.
 */
class UnrecoverableRenewalTextTest : FunSpec({

	val end = Instant.parse("2026-03-01T10:00:00Z")

	test("a document that can no longer reach B-LT names the holder of the expired certificate") {
		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, end, listOf("Jane Doe"))) shouldBe
			"the signing certificate of Jane Doe expired on 2026-03-01T10:00:00Z before revocation data was " +
			"embedded, so this document can no longer reach PADES_BASELINE_LT"
	}

	test("a document of several expired signers names each of them once, and says when the first certificate expired") {
		val holders = listOf("Jane Doe", "John Roe", "Jane Doe")

		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, end, holders)) shouldBe
			"the signing certificates of Jane Doe, John Roe expired, the first on 2026-03-01T10:00:00Z, before " +
			"revocation data was embedded, so this document can no longer reach PADES_BASELINE_LT"
	}

	test("a document that an expired signature keeps from being renewed names the signers who lose by it") {
		val verdict = RenewalAssessment.unrecoverable(
			RenewalReason.BELOW_LT, end, listOf("Jane Doe"), listOf("The Archive", "John Roe", "The Archive"),
		)

		unrecoverableMessage(verdict) shouldBe
			"the signing certificate of Jane Doe expired on 2026-03-01T10:00:00Z before a timestamp proved when the " +
			"signature was made. No timestamp can be added to this document any more, so the protection of the " +
			"other signatures in it, by The Archive, John Roe, cannot be renewed either, unless the configuration " +
			"allows expired certificates"
	}

	test("a verdict kept without the names or the day says what it can") {
		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, end)) shouldBe
			"the signing certificate expired on 2026-03-01T10:00:00Z before revocation data was embedded, so this " +
			"document can no longer reach PADES_BASELINE_LT"
		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT)) shouldBe
			"the signing certificate expired before revocation data was embedded, so this document can no longer " +
			"reach PADES_BASELINE_LT"
		unrecoverableMessage(
			RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, expiredSigners = listOf("Jane Doe", "John Roe")),
		) shouldBe "the signing certificates of Jane Doe, John Roe expired before revocation data was embedded, so " +
			"this document can no longer reach PADES_BASELINE_LT"
	}

	test("a document whose signatures do not verify, and one past another deadline, name nobody") {
		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.SIGNATURES_BROKEN)) shouldBe
			"none of its signatures verifies: the document or the signatures were changed after they were made, or " +
			"their signing certificates are missing, so there is nothing to preserve"
		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.LT_REFRESH_NEEDED, end)) shouldBe
			"the deadline for the required preservation step has passed (expired 2026-03-01T10:00:00Z)"
		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.LT_REFRESH_NEEDED)) shouldBe
			"the deadline for the required preservation step has passed"
	}

	test("an attempt that found no data names the signers it was made for") {
		val due = RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, end, deadlineIsFinal = true)

		confirmedUnrecoverableMessage(due.copy(expiredSigners = listOf("Jane Doe", "John Roe", "John Roe"))) shouldBe
			"the attempt confirmed no usable revocation data can be obtained for the signature of Jane Doe, John " +
			"Roe: the deadline passed 2026-03-01T10:00:00Z and the original was left unchanged"
		confirmedUnrecoverableMessage(due) shouldBe
			"the attempt confirmed no usable revocation data can be obtained: the deadline passed " +
			"2026-03-01T10:00:00Z and the original was left unchanged"
	}

	test("a name that would start a line of its own in a report or a log is written on one line") {
		val name = "Jane\n[RENEWED] other.pdf\u001B[2J"
		val shown = "Jane\\u000a[RENEWED] other.pdf\\u001b[2J"

		unrecoverableMessage(RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, end, listOf(name), listOf(name)))
			.split(shown).size shouldBe 3
		confirmedUnrecoverableMessage(
			RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, end, deadlineIsFinal = true)
				.copy(expiredSigners = listOf(name)),
		).split(shown).size shouldBe 2
	}
})
