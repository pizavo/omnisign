package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.KeyStore

/**
 * Unit tests for [SignatureSpaceErrorDetector].
 *
 * The PDFBox wording asserted here is PDFBox's own, taken verbatim from a real overflow observed while
 * signing with a deliberately undersized `/Contents` reservation. DSS checks the size before PDFBox
 * does, so two tests overflow the reservation through DSS itself, signing with the committed
 * end-to-end signer's key and timestamping with a timestamp authority on the loopback interface, and
 * hand the detector what DSS throws.
 */
class SignatureSpaceErrorDetectorTest : FunSpec({

	val detector = SignatureSpaceErrorDetector()

	val pdfBoxMessage =
		"Can't write signature, not enough space; adjust it with SignatureOptions.setPreferredSignatureSize"

	val dssMessage = "Unable to save a document. Reason : The signature size [13312] is too small for the " +
		"signature value with a length [13500]. Use setContentSize(...) method to define a bigger length."

	val password = "test1234"

	/** The bytes of the end-to-end fixture [name]. */
	fun resource(name: String): ByteArray =
		SignatureSpaceErrorDetectorTest::class.java.getResourceAsStream("/e2e/$name")!!.use { it.readBytes() }

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): InMemoryDocument {
		val out = ByteArrayOutputStream()
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
		return InMemoryDocument(out.toByteArray())
	}

	/** A reservation far smaller than any signature or timestamp token. */
	val undersized = 64

	test("recognises PDFBox's overflow message when DSS has wrapped it") {
		val wrapped = DSSException(
			"Unable to save a document. Reason : $pdfBoxMessage",
			IOException(pdfBoxMessage),
		)

		detector.isSignatureTooLarge(wrapped).shouldBeTrue()
	}

	test("recognises the overflow deep in the cause chain") {
		val nested = RuntimeException("outer", IllegalStateException("middle", IOException(pdfBoxMessage)))

		detector.isSignatureTooLarge(nested).shouldBeTrue()
	}

	test("recognises DSS's refusal of a signature larger than its reservation, wrapped or not") {
		detector.isSignatureTooLarge(IllegalArgumentException(dssMessage)).shouldBeTrue()
		detector.isSignatureTooLarge(DSSException("outer", IllegalArgumentException(dssMessage))).shouldBeTrue()
	}

	test("recognises what DSS throws when a signature does not fit its reservation") {
		val p12 = tempfile(suffix = ".p12").apply { writeBytes(resource("signer.test.p12")) }
		Pkcs12SignatureToken(p12, KeyStore.PasswordProtection(password.toCharArray())).use { token ->
			val key = token.keys.first()
			val service = PAdESService(CommonCertificateVerifier()).apply {
				setPdfObjFactory(PdfBoxNativeObjectFactory())
			}
			val parameters = PAdESSignatureParameters().apply {
				setSignatureLevel(SignatureLevel.PAdES_BASELINE_B)
				setSigningCertificate(key.certificate)
				certificateChain = key.certificateChain.toMutableList()
				contentSize = undersized
			}
			val document = plainPdf()
			val signatureValue = token.sign(service.getDataToSign(document, parameters), parameters.digestAlgorithm, key)

			val failure = shouldThrowAny { service.signDocument(document, parameters, signatureValue) }

			detector.isSignatureTooLarge(failure).shouldBeTrue()
		}
	}

	test("recognises what DSS throws when a document timestamp does not fit its reservation") {
		LocalTestTsa.start(resource("tsa.test.p12"), password).use { tsa ->
			val service = PAdESService(CommonCertificateVerifier()).apply {
				setPdfObjFactory(PdfBoxNativeObjectFactory())
				setTspSource(OnlineTSPSource(tsa.url).apply { setDataLoader(TimestampDataLoader()) })
			}
			val parameters = PAdESTimestampParameters().apply { contentSize = undersized }

			val failure = shouldThrowAny { service.timestamp(plainPdf(), parameters) }

			detector.isSignatureTooLarge(failure).shouldBeTrue()
		}
	}

	test("does not claim unrelated failures") {
		detector.isSignatureTooLarge(IOException("Stream closed")).shouldBeFalse()
		detector.isSignatureTooLarge(DSSException("Unable to save a document. Reason : disk full")).shouldBeFalse()
		detector.isSignatureTooLarge(
			IllegalArgumentException("Unable to create a visual signature. The signature field box is too small!"),
		).shouldBeFalse()
	}

	test("tolerates an exception with no message anywhere in the chain") {
		detector.isSignatureTooLarge(RuntimeException(IOException())).shouldBeFalse()
	}
})
