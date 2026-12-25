package cz.pizavo.omnisign.domain.model.trust

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Clock

/**
 * Verifies how [TrustedListRefreshFailure.of] collapses a refresh session's failures into
 * one aggregate: the EU LOTL is prioritised over any custom-list failures, and the
 * custom-only cases split by count into [TrustedListRefreshFailure.CustomList] and
 * [TrustedListRefreshFailure.Multiple]. Every case names the custom lists that failed, and
 * gives the reason of each source that did.
 */
class TrustedListRefreshFailureTest : FunSpec({

	val at = Clock.System.now()
	val listA = UnrefreshedTrustedList("A", "refused")
	val listB = UnrefreshedTrustedList("B", "timed out")

	test("no failures resolve to null") {
		TrustedListRefreshFailure.of(lotlReason = null, failedCustomLists = emptyList(), at = at) shouldBe null
	}

	test("an EU LOTL failure alone resolves to EuLotl") {
		TrustedListRefreshFailure.of(lotlReason = "offline", failedCustomLists = emptyList(), at = at) shouldBe
			TrustedListRefreshFailure.EuLotl("offline", at)
	}

	test("the EU LOTL failing alongside custom lists resolves to EuLotlAndOthers naming them") {
		TrustedListRefreshFailure.of(lotlReason = "offline", failedCustomLists = listOf(listA, listB), at = at) shouldBe
			TrustedListRefreshFailure.EuLotlAndOthers("offline", listOf(listA, listB), at)
	}

	test("the EU LOTL failing with a single custom list still resolves to EuLotlAndOthers") {
		TrustedListRefreshFailure.of(lotlReason = "offline", failedCustomLists = listOf(listA), at = at) shouldBe
			TrustedListRefreshFailure.EuLotlAndOthers("offline", listOf(listA), at)
	}

	test("a single custom failure names the list") {
		TrustedListRefreshFailure.of(lotlReason = null, failedCustomLists = listOf(listA), at = at) shouldBe
			TrustedListRefreshFailure.CustomList("A", "refused", at)
	}

	test("multiple custom failures without the LOTL resolve to Multiple naming them") {
		TrustedListRefreshFailure.of(lotlReason = null, failedCustomLists = listOf(listA, listB), at = at) shouldBe
			TrustedListRefreshFailure.Multiple(listOf(listA, listB), at)
	}
})
