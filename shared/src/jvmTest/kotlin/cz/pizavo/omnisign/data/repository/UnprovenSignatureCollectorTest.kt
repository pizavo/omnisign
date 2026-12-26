package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.status.MessageStatus
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.validation.status.SignatureStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk

/** Verifies which signatures [UnprovenSignatureCollector] keeps, and when a verifier gets one ([collectUnproven]). */
class UnprovenSignatureCollectorTest : FunSpec({

	/** What DSS says of the signatures called [ids], whose certificates have expired. */
	fun expired(vararg ids: String) = SignatureStatus().apply {
		message = "Expired signature found."
		ids.forEach { id ->
			val signature = mockk<AdvancedSignature> { every { this@mockk.id } returns id }
			addRelatedTokenAndErrorMessage(signature, "The signing certificate has expired.")
		}
	}

	test("every signature DSS complains of is kept, from each complaint, and another complaint keeps none") {
		val collector = UnprovenSignatureCollector()
		collector.signatures.shouldBeEmpty()

		collector.alert(MessageStatus().apply { message = "Something else is wrong" })
		collector.signatures.shouldBeEmpty()

		collector.alert(expired("S-1", "S-2"))
		collector.alert(expired("S-3"))
		collector.signatures shouldBe setOf("S-1", "S-2", "S-3")
	}

	test("a verifier that refuses expired certificates collects instead, and one that allows them stays as it is") {
		val strict = CommonCertificateVerifier()
		val lenient = CommonCertificateVerifier().apply { alertOnExpiredCertificate = null }

		val collector = strict.collectUnproven()

		strict.alertOnExpiredCertificate shouldBeSameInstanceAs collector
		lenient.collectUnproven().signatures.shouldBeEmpty()
		lenient.alertOnExpiredCertificate.shouldBeNull()
	}
})
