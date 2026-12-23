package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.config.RenewalJob
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies [belowLtText], the words in which the `schedule job` commands say whether a job promotes the documents
 * that carry no long-term validation material.
 */
class RenewalJobTextTest : FunSpec({

	test("a job promotes documents below B-LT unless it was told not to") {
		val job = RenewalJob(name = "nightly", globs = listOf("/archive/*.pdf"))

		job.belowLtText() shouldBe "promoted to B-LTA"
		job.copy(promoteBelowLt = false).belowLtText() shouldBe "skipped (--no-promote)"
	}
})
