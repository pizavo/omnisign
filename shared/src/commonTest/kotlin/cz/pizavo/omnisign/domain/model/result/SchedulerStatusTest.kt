package cz.pizavo.omnisign.domain.model.result

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly

/**
 * Verifies which states of the daily renewal job count as set up.
 */
class SchedulerStatusTest : FunSpec({

	test("a job that is switched off is set up, as one that is on, and only a missing one is not") {
		SchedulerStatus.entries.filter { it.isSetUp } shouldContainExactly
			listOf(SchedulerStatus.INSTALLED, SchedulerStatus.SWITCHED_OFF)
	}
})
