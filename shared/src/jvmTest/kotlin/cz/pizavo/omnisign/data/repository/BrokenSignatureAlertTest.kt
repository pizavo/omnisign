package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.SilentOnStatusAlert
import eu.europa.esig.dss.alert.exception.AlertException
import eu.europa.esig.dss.alert.status.MessageStatus
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.validation.status.SignatureStatus
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies that [BrokenSignatureAlert] lets an operation go on without the signatures known to be broken and stops it
 * for any other, and that [passOver] puts it in the place of the alerts that throw, and of no other.
 */
class BrokenSignatureAlertTest : FunSpec({

	/** DSS's complaint about the signatures called [ids]. */
	fun complaintAbout(vararg ids: String) = SignatureStatus().apply {
		message = "Error on signature augmentation"
		ids.forEach { id ->
			val signature = mockk<AdvancedSignature> { every { this@mockk.id } returns id }
			addRelatedTokenAndErrorMessage(signature, "Cryptographic signature verification has failed.")
		}
	}

	test("signatures known to be broken do not stop the operation") {
		shouldNotThrowAny { BrokenSignatureAlert(setOf("S-1", "S-2")).alert(complaintAbout("S-1", "S-2")) }
	}

	test("another signature beside a broken one stops the operation, and is named") {
		shouldThrow<AlertException> {
			BrokenSignatureAlert(setOf("S-1")).alert(complaintAbout("S-1", "S-2"))
		}.message shouldContain "S-2: Cryptographic signature verification has failed."
	}

	test("a complaint that names no signature stops the operation, as it does in DSS") {
		shouldThrow<AlertException> { BrokenSignatureAlert(setOf("S-1")).alert(complaintAbout()) }
		shouldThrow<AlertException> {
			BrokenSignatureAlert(setOf("S-1")).alert(MessageStatus().apply { message = "Something else is wrong" })
		}.message shouldContain "Something else is wrong"
	}

	test("a verifier passes over the broken signatures in every alert that throws for a signature") {
		val verifier = CommonCertificateVerifier().apply { passOver(setOf("S-1")) }

		listOf(
			verifier.alertOnInvalidSignature,
			verifier.alertOnExpiredCertificate,
			verifier.alertOnNotYetValidCertificate,
			verifier.augmentationAlertOnSelfSignedCertificateChains,
			verifier.augmentationAlertOnSignatureWithoutCertificates,
		).forEach { alert ->
			alert.shouldBeInstanceOf<BrokenSignatureAlert>()
			shouldNotThrowAny { alert.alert(complaintAbout("S-1")) }
			shouldThrow<AlertException> { alert.alert(complaintAbout("S-2")) }
		}
	}

	test("a verifier keeps an alert that is off, and all of them when no signature is broken") {
		val lenient = CommonCertificateVerifier().apply {
			alertOnInvalidSignature = null
			alertOnExpiredCertificate = null
			alertOnNotYetValidCertificate = null
			augmentationAlertOnSelfSignedCertificateChains = null
			augmentationAlertOnSignatureWithoutCertificates = null
			passOver(setOf("S-1"))
		}
		val own = SilentOnStatusAlert()
		val strict = CommonCertificateVerifier().apply {
			alertOnInvalidSignature = own
			passOver(emptySet())
		}

		lenient.alertOnInvalidSignature.shouldBeNull()
		lenient.alertOnExpiredCertificate.shouldBeNull()
		lenient.alertOnNotYetValidCertificate.shouldBeNull()
		lenient.augmentationAlertOnSelfSignedCertificateChains.shouldBeNull()
		lenient.augmentationAlertOnSignatureWithoutCertificates.shouldBeNull()
		strict.alertOnInvalidSignature shouldBeSameInstanceAs own
	}

	test("the parameters of an operation let a certificate be missing only where a signature is broken") {
		listOf(setOf("S-1") to true, emptySet<String>() to false).forEach { (broken, lets) ->
			PAdESSignatureParameters().apply { passOver(broken) }.isGenerateTBSWithoutCertificate shouldBe lets
		}
	}
})
