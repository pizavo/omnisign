package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.Date

/** Verifies which timestamps [CountingTimestampVerifier] lets DSS take for proof, and which of them it notes. */
class CountingTimestampVerifierTest : FunSpec({

	test("a timestamp proves something, and is noted, when DSS accepts it and no verdict has refused it") {
		listOf(true to true, true to false, false to true).forEach { (mayProve, isIntact) ->
			val timestamp = mockk<TimestampToken>(relaxed = true) {
				every { isMessageImprintDataIntact } returns isIntact
				every { isSignatureIntact } returns true
			}
			val check = mockk<OcspResponderVerifier>(relaxed = true) {
				every { mayProve(timestamp) } returns mayProve
				every { isCertificateChainValid(any(), any(), Context.TIMESTAMP) } returns true
			}
			val verifier = CountingTimestampVerifier(check).apply {
				trustAnchorVerifier = mockk { every { isTrustedCertificateChain(any(), any(), any()) } returns true }
				revocationDataVerifier = check
			}

			verifier.isAcceptable(timestamp, emptyList(), Date()) shouldBe (mayProve && isIntact)
			verify(exactly = if (mayProve && isIntact) 1 else 0) { check.noteProof(timestamp) }
		}
	}
})
