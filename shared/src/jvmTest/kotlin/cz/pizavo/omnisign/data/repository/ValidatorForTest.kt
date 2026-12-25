package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import eu.europa.esig.dss.cades.validation.CMSDocumentValidator
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.policy.ValidationPolicy
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.pdfa.validation.PDFADocumentValidator
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [validatorFor]: a PDF is checked against PDF/A only when the policy asks for it, by naming the
 * profiles it accepts or by wanting the document to comply, and not when it sets the check's level to ignore it.
 * A document of no kind DSS knows is refused as DSS refuses it, and a signature file that takes too long to work
 * with by its [DocumentWork]. [DssValidationRepository] goes by it, so that the diagnostic data speaks of PDF/A
 * under such a policy alone.
 */
class ValidatorForTest : FunSpec({

	val folder = tempdir()
	val trustStore = FileTrustStore(tempdir().toPath())

	/** A PDF with one blank page and no signature. */
	val pdf = ByteArrayOutputStream().also { out ->
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
	}.toByteArray()

	/** DSS's default validation policy with [checks] as its PDF/A checks, in a file of its own. */
	fun policyFile(name: String, checks: String): File {
		val xml = ValidatorForTest::class.java.getResource("/policy/constraint.xml")?.readText()
			?: error("DSS's default validation policy is not on the classpath")
		val changed = xml.replace("</PDFAConstraints>", "$checks</PDFAConstraints>")
		check(changed != xml) { "DSS's default validation policy has no section for PDF/A" }
		return File(folder, name).also { it.writeText(changed) }
	}

	/** DSS's default validation policy with [checks] as its PDF/A checks. */
	fun policyWith(checks: String): ValidationPolicy = AdESPolicy().load(policyFile("policy.xml", checks))

	val profiles = """<AcceptablePDFAProfiles Level="WARN"><Id>PDF/A-2B</Id></AcceptablePDFAProfiles>"""
	val compliance = """<PDFACompliant Level="WARN" />"""

	test("a PDF is not checked against PDF/A under the default policy") {
		val validator = validatorFor(InMemoryDocument(pdf), AdESPolicy().load(null))

		validator.shouldBeInstanceOf<PDFDocumentValidator>()
		validator.shouldNotBeInstanceOf<PDFADocumentValidator>()
	}

	test("a PDF is checked against PDF/A under a policy with either of the two checks") {
		listOf(profiles, compliance, profiles + compliance).forEach { checks ->
			validatorFor(InMemoryDocument(pdf), policyWith(checks)).shouldBeInstanceOf<PDFADocumentValidator>()
		}
	}

	test("a check the policy ignores does not count") {
		val ignored = policyWith("""<PDFACompliant Level="IGNORE" />""")

		validatorFor(InMemoryDocument(pdf), ignored).shouldNotBeInstanceOf<PDFADocumentValidator>()
	}

	test("a signature in a file of its own is refused before DSS works with parts that take too long") {
		val costly = CostlyDocuments()
		val policy = AdESPolicy().load(null)

		/** The validator for a signature file with [timestamps], within a second for what lies ahead. */
		fun validator(timestamps: Int) = DocumentWork(DocumentWorkLimits(1.seconds), WorkClock())
			.run { validatorFor(InMemoryDocument(costly.signatureFile(timestamps)), policy) }

		validator(timestamps = 2).shouldBeInstanceOf<CMSDocumentValidator>()
		shouldThrow<DocumentTooCostlyError> { validator(timestamps = 20) }
	}

	test("a document of no kind DSS knows is refused as before") {
		shouldThrow<UnsupportedOperationException> {
			validatorFor(InMemoryDocument("this is not a PDF".encodeToByteArray()), AdESPolicy().load(null))
		}
	}

	test("the diagnostic data names the result for PDF/A only when the policy asks for it") {
		val factory = mockk<DssServiceFactory>(relaxed = true) {
			every { buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
			every { buildValidationCertificateVerifier(any(), any(), any()) } returns
				CertificateVerifierResult(CommonCertificateVerifier(true))
		}
		val repository = DssValidationRepository(
			factory, trustStore, DssWarningSanitizer(), DocumentInputErrorDetector(),
		)

		/** The diagnostic data of [pdf], validated under the policy at [policyPath]. */
		suspend fun diagnosticData(policyPath: String?): String = repository.validateDocument(
			ValidationParameters(
				inputBytes = pdf,
				inputName = "blank.pdf",
				customPolicyPath = policyPath,
				rawReportFormats = setOf(RawReportFormat.XML_DIAGNOSTIC),
			)
		).shouldBeRight().rawReports.getValue(RawReportFormat.XML_DIAGNOSTIC)

		diagnosticData(null) shouldNotContain "PDFAInfo"
		diagnosticData(policyFile("strict.xml", compliance).path) shouldContain "PDFAInfo"
	}
})
