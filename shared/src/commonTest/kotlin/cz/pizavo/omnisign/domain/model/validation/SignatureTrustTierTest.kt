package cz.pizavo.omnisign.domain.model.validation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies [qscdResidenceInfo] — the positive QSCD-residence confirmation surfaced only for the
 * [SignatureTrustTier.QUALIFIED_QSCD] tier, the inverse of DSS's warning that the private key does
 * not reside in a QSCD at (best) signing time. It claims nothing about the certificate's issuance
 * time, since DSS gives the tier on the QSCD status at the best-signature time alone.
 */
class SignatureTrustTierTest : FunSpec({

	test("qscdResidenceInfo confirms QSCD residence at the best-signature time only for QUALIFIED_QSCD") {
		SignatureTrustTier.QUALIFIED_QSCD.qscdResidenceInfo().shouldNotBeNull().english() shouldBe
			"The private key resides in a QSCD at (best) signing time."
	}

	test("qscdResidenceInfo is null for tiers without confirmed QSCD") {
		SignatureTrustTier.QUALIFIED.qscdResidenceInfo().shouldBeNull()
		SignatureTrustTier.NOT_QUALIFIED.qscdResidenceInfo().shouldBeNull()
	}
})
