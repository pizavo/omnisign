package cz.pizavo.omnisign.domain.model.result

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Tests for [renewedTag], the tag that the job log and the CLI's `renew` output give a renewed file: a document
 * brought up to a level it had never held is promoted, a B-LT document whose revocation data was replaced is
 * refreshed, and one whose existing B-LTA protection was renewed is renewed.
 */
class RenewedTagTest : FunSpec({

    test("tags a document extended to B-LTA, or sealed for the first time, as promoted") {
        RenewalReason.BELOW_LT.renewedTag() shouldBe "[PROMOTED]"
        RenewalReason.LT_NOT_SEALED.renewedTag() shouldBe "[PROMOTED]"
    }

    test("tags a B-LT document whose revocation data was replaced as refreshed") {
        RenewalReason.LT_REFRESH_NEEDED.renewedTag() shouldBe "[REFRESHED]"
    }

    test("tags renewed B-LTA protection, and a renewal that names no reason, as renewed") {
        RenewalReason.TIMESTAMP_EXPIRING.renewedTag() shouldBe "[RENEWED]"
        RenewalReason.ALGORITHM_WEAKENING.renewedTag() shouldBe "[RENEWED]"
        null.renewedTag() shouldBe "[RENEWED]"
    }
})
