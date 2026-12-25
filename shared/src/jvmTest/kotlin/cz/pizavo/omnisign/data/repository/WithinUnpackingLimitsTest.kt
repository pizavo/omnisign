package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.pdf.HandwrittenPdf
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that an operation runs within the limits of its document and is refused once something went over them,
 * whatever it made of that, and that a document it opens itself is counted before.
 */
class WithinUnpackingLimitsTest : FunSpec({

	val refusal = ArchivingError.unpacksTooLarge()
	val heavy = HandwrittenPdf().withEntries(800_000)
	val ordinary = HandwrittenPdf().plain()

	test("an operation runs with a budget in force and returns what it returns") {
		withinUnpackingLimits(10, refusal) { (UnpackingBudget.current != null).right() }.shouldBeRight() shouldBe true
	}

	test("an operation in which something went over the limits is refused, whatever it returned") {
		withinUnpackingLimits(10, refusal) {
			runCatching { UnpackingBudget.current?.refuse() }
			"a report".right()
		}.shouldBeLeft() shouldBe refusal
	}

	test("a document that an operation opens itself is counted before the operation starts") {
		var opened = 0

		withinUnpackingLimits(10, refusal, openedDirectly = heavy) { (++opened).right() }.shouldBeLeft() shouldBe
			refusal
		opened shouldBe 0
		withinUnpackingLimits(10, refusal, openedDirectly = ordinary) { (++opened).right() }.shouldBeRight() shouldBe 1
	}
})
