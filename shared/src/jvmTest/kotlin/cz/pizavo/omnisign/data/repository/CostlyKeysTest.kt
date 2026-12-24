package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.validation.reports.Reports
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.RSAKeyGenParameterSpec
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies how DSS judges a document with keys that take too long to use (see [LimitedKeyConverter]): it lists
 * their certificates as it lists any other, takes nothing for signed with such a key, and judges everything else
 * as if the keys were ordinary ones.
 */
class CostlyKeysTest : FunSpec({

	val costly = CostlyDocuments()
	val keys = CostlyKeys()
	val factory = DssServiceFactory(mockk(relaxed = true))

	/** What [read] makes of [document], within a [DocumentWork] that never runs out of time. */
	fun <T> within(document: ByteArray, read: PDFDocumentValidator.() -> T): T =
		DocumentWork(DocumentWorkLimits(1.minutes), WorkClock()).run {
			PDFDocumentValidator(InMemoryDocument(document, "document.pdf")).apply {
				setCertificateVerifier(factory.buildValidationCertificateVerifier(null).verifier)
				setPdfObjFactory(factory.buildPdfObjectFactory())
			}.read()
		}

	/** The reports on [document]. */
	fun reports(document: ByteArray): Reports = within(document) { validateDocument() }

	/** The subjects of the certificates that the one signature of [document] and its DSS dictionary hold. */
	fun subjects(document: ByteArray): List<String> = within(document) {
		signatures.single().completeCertificateSource.certificates.map { it.subject.rfC2253 }
	}

	/** What [reports] say of the one signature. */
	fun judgement(reports: Reports): List<Any?> {
		val signature = reports.diagnosticData.signatures.single()
		return listOf(
			signature.isSignatureIntact,
			signature.isSignatureValid,
			signature.signatureFormat,
			signature.certificateChain.map { it.certificateDN },
			reports.simpleReport.getIndication(signature.id),
			reports.simpleReport.getSubIndication(signature.id),
			reports.simpleReport.getAdESValidationErrors(signature.id).map { it.key },
			reports.simpleReport.getAdESValidationWarnings(signature.id).map { it.key },
		)
	}

	test("the certificates are listed, and the signature is judged as before") {
		val ordinary = costly.certificatesFor(listOf(keys.rsa(), keys.onOwnCurve("P-256"), keys.rsa()))
		val unusable = costly.certificatesFor(
			listOf(
				keys.rsa(exponentBits = 257), keys.onOwnCurve("P-256", orderBits = 258), keys.rsa(modulusBits = 8193),
			)
		)

		subjects(unusable) shouldContainAll listOf("CN=holder 0", "CN=holder 1", "CN=holder 2")
		subjects(unusable) shouldContainExactlyInAnyOrder subjects(ordinary)
		judgement(reports(unusable)) shouldBe judgement(reports(ordinary))
		judgement(reports(unusable)).take(2) shouldBe listOf(true, true)
	}

	test("a signature made with such a key is not taken for a good one") {
		/** An RSA key pair whose public exponent has this many bits. */
		fun rsa(exponentBits: Int): KeyPair = KeyPairGenerator.getInstance("RSA").apply {
			val exponent = BigInteger.ONE.shiftLeft(exponentBits - 1).nextProbablePrime()
			initialize(RSAKeyGenParameterSpec(2048, exponent))
		}.generateKeyPair()

		judgement(reports(costly.signedWith(rsa(exponentBits = 256)))).take(2) shouldBe listOf(true, true)
		judgement(reports(costly.signedWith(rsa(exponentBits = 257)))).take(4) shouldBe
			listOf(false, false, SignatureLevel.PDF_NOT_ETSI, listOf("CN=signer", "CN=authority"))
	}
})
