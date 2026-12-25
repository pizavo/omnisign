package cz.pizavo.omnisign.commands

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretFileReader
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection
import cz.pizavo.omnisign.domain.model.signature.CertificateField
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.*
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module
import java.io.File
import kotlin.time.Instant

/**
 * Behavioral tests for the [Validate] command verifying stdout/stderr output,
 * exit codes, and JSON mode.
 */
class ValidateTest : FunSpec({
	
	val tmpDir = tempdir()
	
	val validationRepository: ValidationRepository = mockk()
	val configRepository: ConfigRepository = mockk()
	
	val defaultConfig = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
		)
	)
	
	val sampleReport = ValidationReport(
		documentName = "test.pdf",
		validationTime = Instant.parse("2026-03-14T10:00:00Z"),
		overallResult = ValidationResult.VALID,
		signatures = listOf(
			SignatureValidationResult(
				signatureId = "sig-1",
				indication = ValidationIndication.TOTAL_PASSED,
				signedBy = "Test Signer",
				signatureLevel = "PAdES-BASELINE-T",
				signatureTime = Instant.parse("2026-03-14T09:00:00Z"),
				certificate = CertificateInfo(
					subjectDN = "CN=Test",
					issuerDN = "CN=CA",
					serialNumber = "1234",
					validFrom = Instant.parse("2025-01-01T00:00:00Z"),
					validTo = Instant.parse("2027-01-01T00:00:00Z"),
				),
			)
		),
	)
	
	val invalidReport = sampleReport.copy(
		overallResult = ValidationResult.INVALID,
		signatures = listOf(sampleReport.signatures.first().copy(indication = ValidationIndication.TOTAL_FAILED)),
	)

	/** [report] with the raw report the validation makes when --report-out asks for one in the default format. */
	fun withRawReport(report: ValidationReport): ValidationReport =
		report.copy(rawReports = mapOf(RawReportFormat.XML_DETAILED to "<DetailedReport/>"))

	/** A new empty file named [name] in the spec's temporary directory. */
	fun tmpFile(name: String) = File(tmpDir, name).also { it.createNewFile() }
	
	extension(
		KoinExtension(
			module {
				single { ValidateDocumentUseCase(validationRepository) }
				single { configRepository }
				single<PasswordCallback> { mockk() }
				single { EnvironmentSecretReader(SecretFileReader(), osName = "Linux") }
			},
			mode = KoinLifecycleMode.Test
		)
	)
	
	beforeTest {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig
		mockkStatic(::loadFormatPreferences)
		every { loadFormatPreferences() } returns FormatPreferences()
	}

	afterTest { unmockkStatic(::loadFormatPreferences) }


	test("successful validation prints report to stdout") {
		val input = tmpFile("signed.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.output shouldContain "Validation Report"
		result.output shouldContain "test.pdf"
		result.output shouldContain "VALID"
		result.output shouldContain "Test Signer"
		result.statusCode shouldBe 0
	}

	test("the report writes its dates in the format config date-format set") {
		val input = tmpFile("dated.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()
		every { loadFormatPreferences() } returns FormatPreferences(DateFormat.ISO_8601)

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.output shouldContain "Validation time: 2026-03-14, "
		result.output shouldContain "  Time:           2026-03-14, "
		result.output shouldNotContain "March"
		result.statusCode shouldBe 0
	}
	
	test("validation error exits with code 1") {
		val input = tmpFile("bad.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns ValidationError.ValidationFailed(
			text = LocalizableText.Literal("Document is corrupted"),
		).left()
		
		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		
		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Validation Error: Document is corrupted"
	}

	test("an invalid signature exits with status 2 after printing the report") {
		val input = tmpFile("invalid.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns invalidReport.right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.output shouldContain "Overall result:  INVALID"
		result.output shouldContain "Test Signer"
		result.statusCode shouldBe 2
	}

	test("an indeterminate result exits with status 3 after printing the report") {
		val input = tmpFile("indeterminate.pdf")
		val indeterminateReport = sampleReport.copy(
			overallResult = ValidationResult.INDETERMINATE,
			signatures = listOf(
				sampleReport.signatures.first().copy(indication = ValidationIndication.INDETERMINATE)
			),
		)
		coEvery { validationRepository.validateDocument(any()) } returns indeterminateReport.right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.output shouldContain "Overall result:  INDETERMINATE"
		result.statusCode shouldBe 3
	}

	test("a signature that only a rejected timestamp would prove exits with status 3 and says why, as JSON too") {
		val input = tmpFile("rejected-timestamp.pdf")
		val rejected = TimestampValidationResult(
			timestampId = "ts-1",
			type = "Signature timestamp",
			indication = ValidationIndication.TOTAL_PASSED,
			errors = listOf(LocalizableText.of(MessageKey.VALIDATION_TIMESTAMP_POLICY_UNTRUSTED)),
			policyUntrusted = true,
		)
		val report = sampleReport.copy(
			overallResult = ValidationResult.INDETERMINATE,
			signatures = listOf(
				sampleReport.signatures.first().copy(
					indication = ValidationIndication.INDETERMINATE,
					subIndication = "OUT_OF_BOUNDS_NOT_REVOKED",
					errors = listOf(LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)),
					timestamps = listOf(rejected),
				),
			),
		)
		coEvery { validationRepository.validateDocument(any()) } returns report.right()

		val text = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		val json = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))

		text.statusCode shouldBe 3
		text.stdout shouldContain "A timestamp distrusted by policy is no proof of when this signature was made"
		json.statusCode shouldBe 3
		val written = Json.parseToJsonElement(json.stdout).jsonObject.getValue("report").jsonObject
		written["overallResult"] shouldBe JsonPrimitive("INDETERMINATE")
		written.getValue("signatures").jsonArray.single().jsonObject["indication"] shouldBe JsonPrimitive("INDETERMINATE")
	}

	test("a document without signatures exits with status 4 after printing the report") {
		val input = tmpFile("unsigned.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns
			sampleReport.copy(overallResult = ValidationResult.NO_SIGNATURES, signatures = emptyList()).right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.output shouldContain "Overall result:  NO_SIGNATURES"
		result.output shouldContain "No signatures found in the document."
		result.statusCode shouldBe 4
	}

	test("validate --quiet prints nothing for any verdict, which the exit status gives, and still writes the report") {
		val verdicts = mapOf(
			sampleReport to 0,
			invalidReport to 2,
			sampleReport.copy(overallResult = ValidationResult.INDETERMINATE) to 3,
			sampleReport.copy(overallResult = ValidationResult.NO_SIGNATURES, signatures = emptyList()) to 4,
		)
		for ((report, status) in verdicts) {
			val input = tmpFile("quiet-${report.overallResult}.pdf")
			val reportOut = File(tmpDir, "quiet-${report.overallResult}.xml").absolutePath
			val parameters = slot<ValidationParameters>()
			coEvery { validationRepository.validateDocument(capture(parameters)) } returns withRawReport(report).right()

			val result = Omnisign().test(
				listOf("--quiet", "validate", "-f", input.absolutePath, "--detailed", "--report-out", reportOut)
			)

			result.output shouldBe ""
			result.statusCode shouldBe status
			parameters.captured.rawReportFormats shouldBe setOf(RawReportFormat.XML_DETAILED)
			File(reportOut).readText() shouldBe "<DetailedReport/>"
		}
	}

	test("--report-out writes the raw report in the format asked for, and none is asked of the validation without it") {
		val input = tmpFile("raw.pdf")
		val reportOut = File(tmpDir, "new-folder/raw.xml")
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns
			sampleReport.copy(rawReports = mapOf(RawReportFormat.XML_SIMPLE to "<Name>Jiří</Name>")).right()
		val validation = listOf("validate", "-f", input.absolutePath)
		val reportOptions = listOf("--report-out", reportOut.absolutePath, "--report-format", "XML_SIMPLE")

		val text = Omnisign().test(validation + reportOptions)

		text.stdout shouldContain "Raw report (XML_SIMPLE) written to: ${reportOut.absolutePath}"
		text.statusCode shouldBe 0
		parameters.captured.rawReportFormats shouldBe setOf(RawReportFormat.XML_SIMPLE)
		reportOut.readText() shouldBe "<Name>Jiří</Name>"

		val json = Omnisign().test(listOf("--json") + validation + reportOptions).stdout
			.let { Json.parseToJsonElement(it).jsonObject }
		json["rawReportPath"] shouldBe JsonPrimitive(reportOut.absolutePath)

		Omnisign().test(validation).output shouldNotContain "Raw report"
		parameters.captured.rawReportFormats shouldBe emptySet()
	}

	test("a raw report that cannot be written leaves the verdict printed, is named on stderr, and gives status 1") {
		val input = tmpFile("raw-unwritable.pdf")
		val target = File(tmpFile("not-a-folder"), "raw.xml").absolutePath

		for (report in listOf(sampleReport, invalidReport)) {
			coEvery { validationRepository.validateDocument(any()) } returns withRawReport(report).right()
			val arguments = listOf("validate", "-f", input.absolutePath, "--report-out", target)

			val text = Omnisign().test(arguments)
			val json = Omnisign().test(listOf("--json") + arguments)
			val quiet = Omnisign().test(listOf("--quiet") + arguments)

			text.stdout shouldContain "Overall result:  ${report.overallResult}"
			text.stdout shouldNotContain "Raw report"
			Json.parseToJsonElement(json.stdout).jsonObject.let {
				it["success"] shouldBe JsonPrimitive(true)
				it.getValue("report").jsonObject["overallResult"] shouldBe JsonPrimitive(report.overallResult.name)
				it["rawReportPath"] shouldBe JsonNull
				it["error"] shouldBe JsonNull
			}
			quiet.stdout shouldBe ""
			for (result in listOf(text, json, quiet)) {
				result.stderr shouldContain "❌ Could not write $target: "
				result.stderr shouldContain "Nothing was written there, and a file that was there is unchanged."
				result.stderr shouldContain
					"The document was validated all the same, with the result ${report.overallResult}."
				result.stderr shouldNotContain "Validation Error"
				result.statusCode shouldBe 1
			}
		}
	}

	test("a raw report the validation could not produce leaves the verdict printed and the file there unchanged") {
		val input = tmpFile("raw-missing.pdf")
		val target = tmpFile("raw-missing.xml").apply { writeText("an earlier report") }
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

		val result = Omnisign().test(
			listOf("validate", "-f", input.absolutePath) +
				listOf("--report-out", target.absolutePath, "--report-format", "XML_ETSI")
		)

		result.stdout shouldContain "Overall result:  VALID"
		result.stdout shouldNotContain "Raw report"
		result.stderr shouldContain
			"❌ Could not write ${target.absolutePath}: the validation could not produce the XML_ETSI report"
		result.stderr shouldContain "Nothing was written there, and a file that was there is unchanged."
		result.statusCode shouldBe 1
		target.readText() shouldBe "an earlier report"
	}

	test("validate --quiet still prints why a document could not be validated") {
		val input = tmpFile("quiet-bad.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns ValidationError.ValidationFailed(
			text = LocalizableText.Literal("Document is corrupted"),
		).left()

		val result = Omnisign().test(listOf("--quiet", "validate", "-f", input.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Validation Error: Document is corrupted"
	}

	test("validate --quiet leaves the --json output complete") {
		val input = tmpFile("quiet-json.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns invalidReport.right()
		val complete = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))

		val result = Omnisign().test(listOf("--json", "--quiet", "validate", "-f", input.absolutePath))

		result.stdout shouldBe complete.stdout
		result.stdout shouldContain "\"overallResult\":\"INVALID\""
		result.statusCode shouldBe 2
	}

	test("validate --json outputs structured JSON on success") {
		val input = tmpFile("signed2.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()
		
		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))
		
		result.output shouldContain "\"success\""
		result.output shouldContain "\"overallResult\""
		result.output shouldContain "test.pdf"
		result.statusCode shouldBe 0
	}
	
	test("a document that is not a PDF exits with status 1 and says what is wrong with it") {
		val input = tmpFile("letter.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns
				ValidationError.invalidDocument(details = "Document format not recognized/handled").left()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Validation Error: The file could not be read: it is not a valid PDF, it is " +
				"damaged, or it needs a password to open"
		result.stderr shouldContain "Document format not recognized/handled"
	}

	test("validate --json outputs JSON error with exit code 1") {
		val input = tmpFile("bad2.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns ValidationError.ValidationFailed(
			text = LocalizableText.Literal("File not a PDF"),
		).left()
		
		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))
		
		result.output shouldContain "\"success\""
		result.output shouldContain "File not a PDF"
		result.statusCode shouldBe 1
	}

	test("validate --json writes every key of the envelope and the report, also those empty, false or null") {
		val input = tmpFile("bare.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))

		val output = Json.parseToJsonElement(result.stdout).jsonObject
		output.keys shouldBe setOf("success", "report", "rawReportPath", "error")
		output["rawReportPath"] shouldBe JsonNull
		output["error"] shouldBe JsonNull
		val report = output.getValue("report").jsonObject
		report["tlWarnings"] shouldBe JsonArray(emptyList())
		report["notices"] shouldBe JsonArray(emptyList())
		report["timestamps"] shouldBe JsonArray(emptyList())
		report["overallTrustTier"] shouldBe JsonNull
		report["overallEuLotlBacked"] shouldBe JsonPrimitive(false)
		report.getValue("summary").jsonObject["policyUntrusted"] shouldBe JsonPrimitive(0)
		val signature = report.getValue("signatures").jsonArray.single().jsonObject
		signature["euLotlBacked"] shouldBe JsonPrimitive(false)
		signature["policyUntrusted"] shouldBe JsonPrimitive(false)
		signature["subIndication"] shouldBe JsonNull
		signature["errors"] shouldBe JsonArray(emptyList())
		val certificate = signature.getValue("certificate").jsonObject
		certificate["isQualified"] shouldBe JsonPrimitive(false)
		certificate["chain"] shouldBe JsonArray(emptyList())
		result.statusCode shouldBe 0
	}

	test("a date the validation could not find is null in the --json output and Unknown in the report") {
		val input = tmpFile("undated.pdf")
		val signature = sampleReport.signatures.single()
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.copy(
			signatures = listOf(
				signature.copy(
					signatureTime = null,
					certificate = signature.certificate.copy(validFrom = null, validTo = null),
				),
			),
		).right()

		val json = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath)).stdout
		val text = Omnisign().test(listOf("validate", "-f", input.absolutePath)).stdout

		val written = Json.parseToJsonElement(json).jsonObject.getValue("report").jsonObject
			.getValue("signatures").jsonArray.single().jsonObject
		written["signatureTime"] shouldBe JsonNull
		written.getValue("certificate").jsonObject["validFrom"] shouldBe JsonNull
		written.getValue("certificate").jsonObject["validTo"] shouldBe JsonNull
		text.lines().filter { it.endsWith(" Unknown") }.map { it.substringBefore(':').trim() } shouldBe
			listOf("Time", "Valid from", "Valid to")
	}

	test("validate --json writes every key of a failure, with null for the report and the error's empty parts") {
		val input = tmpFile("bare-bad.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns ValidationError.ValidationFailed(
			text = LocalizableText.Literal("File not a PDF"),
		).left()

		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("report", JsonNull)
			put("rawReportPath", JsonNull)
			putJsonObject("error") {
				put("message", "File not a PDF")
				put("details", JsonNull)
				put("cause", JsonNull)
			}
		}
		result.statusCode shouldBe 1
	}

	test("validate refuses a --report-out that names the document or the policy, and leaves both as they were") {
		val document = tmpFile("report-over-document.pdf").apply { writeText("signed") }
		val policy = tmpFile("report-over-policy.xml").apply { writeText("policy") }
		val validation = listOf("validate", "-f", document.absolutePath, "-p", policy.absolutePath)

		listOf(document to "--file", policy to "--policy").forEach { (target, option) ->
			val result = Omnisign().test(validation + listOf("--report-out", target.absolutePath))

			result.statusCode shouldBe 1
			result.stderr shouldContain "--report-out names the same file as $option, so the report would overwrite it."
		}
		document.readText() shouldBe "signed"
		policy.readText() shouldBe "policy"
		coVerify(exactly = 0) { validationRepository.validateDocument(match { it.inputName == document.name }) }
	}

	test("validate --json reports a --report-out that names the document as JSON, with every key") {
		val document = tmpFile("report-over-document-json.pdf").apply { writeText("signed") }

		val result = Omnisign().test(
			listOf("--json", "validate", "-f", document.absolutePath, "--report-out", document.absolutePath)
		)

		result.statusCode shouldBe 1
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("report", JsonNull)
			put("rawReportPath", JsonNull)
			putJsonObject("error") {
				put(
					"message",
					"--report-out names the same file as --file, so the report would overwrite it. " +
							"Choose another path for --report-out.",
				)
				put("details", JsonNull)
				put("cause", JsonNull)
			}
		}
		document.readText() shouldBe "signed"
		coVerify(exactly = 0) { validationRepository.validateDocument(match { it.inputName == document.name }) }
	}

	test("validate refuses a --report-out that names the policy file the configuration names, and leaves it intact") {
		val document = tmpFile("report-over-configured.pdf").apply { writeText("signed") }
		val policy = tmpFile("report-over-configured.xml").apply { writeText("policy") }
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				validation = ValidationConfig(
					policyType = ValidationPolicyType.CUSTOM_FILE,
					customPolicyPath = policy.absolutePath,
				),
			),
		)

		val result = Omnisign().test(
			listOf("validate", "-f", document.absolutePath, "--report-out", policy.absolutePath)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "--report-out names the same file as the validation policy file the " +
				"configuration names, so the report would overwrite it."
		policy.readText() shouldBe "policy"
		coVerify(exactly = 0) { validationRepository.validateDocument(match { it.inputName == document.name }) }
	}

	test("validate lets --report-out name the configured policy file when the run does not read it") {
		val document = tmpFile("report-over-unread.pdf").apply { writeText("signed") }
		val configured = tmpFile("report-over-unread.xml").apply { writeText("policy") }
		val other = tmpFile("report-over-unread-other.xml").apply { writeText("other") }
		coEvery { validationRepository.validateDocument(any()) } returns withRawReport(sampleReport).right()
		val runs = mapOf(
			ValidationPolicyType.CUSTOM_FILE to listOf("-p", other.absolutePath),
			ValidationPolicyType.DEFAULT_ETSI to emptyList(),
		)

		runs.forEach { (type, policyOption) ->
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
				global = defaultConfig.global.copy(
					validation = ValidationConfig(policyType = type, customPolicyPath = configured.absolutePath),
				),
			)

			val result = Omnisign().test(
				listOf("validate", "-f", document.absolutePath, "--report-out", configured.absolutePath) + policyOption
			)

			result.statusCode shouldBe 0
		}
		coVerify(exactly = 2) { validationRepository.validateDocument(match { it.inputName == document.name }) }
	}

	test("validate leaves a configured policy path that is no valid path at all for the validation to report") {
		val document = tmpFile("configured-invalid-path.pdf").apply { writeText("signed") }
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				validation = ValidationConfig(
					policyType = ValidationPolicyType.CUSTOM_FILE,
					customPolicyPath = "policy\u0000.xml",
				),
			),
		)
		coEvery { validationRepository.validateDocument(any()) } returns withRawReport(sampleReport).right()
		val report = tmpFile("configured-invalid-path.xml")

		val result = Omnisign().test(
			listOf("validate", "-f", document.absolutePath, "--report-out", report.absolutePath)
		)

		result.statusCode shouldBe 0
		coVerify(exactly = 1) { validationRepository.validateDocument(match { it.inputName == document.name }) }
	}

	test("validate --json gives the verdict in the exit status too") {
		val input = tmpFile("invalid2.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns invalidReport.right()

		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))

		result.output shouldContain "\"success\":true"
		result.output shouldContain "\"overallResult\":\"INVALID\""
		result.statusCode shouldBe 2
	}
	
	test("qualification errors are shown under Qualification section, not under Errors") {
		val input = tmpFile("qual.pdf")
		val reportWithQualification = sampleReport.copy(
			signatures = listOf(
				sampleReport.signatures.first().copy(
					qualificationErrors = listOf("Unable to build a certificate chain up to a trusted list!"),
					qualificationWarnings = listOf("The signing certificate does not have an expected key-usage!"),
				)
			)
		)
		coEvery { validationRepository.validateDocument(any()) } returns reportWithQualification.right()
		
		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		
		result.output shouldContain "Qualification"
		result.output shouldContain "Unable to build a certificate chain"
		result.output shouldContain "expected key-usage"
		val errorsIdx = result.output.indexOf("❌ Errors:")
		errorsIdx shouldBe -1
		result.statusCode shouldBe 0
	}
	
	test("trust tier is shown for qualified signatures") {
		val input = tmpFile("qualified.pdf")
		val qualifiedReport = sampleReport.copy(
			signatures = listOf(
				sampleReport.signatures.first().copy(
					trustTier = SignatureTrustTier.QUALIFIED_QSCD,
				)
			)
		)
		coEvery { validationRepository.validateDocument(any()) } returns qualifiedReport.right()
		
		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		
		result.output shouldContain "Trust tier:"
		result.output shouldContain "Qualified"
		result.statusCode shouldBe 0
	}
	
	test("trust tier is omitted for non-qualified signatures") {
		val input = tmpFile("nonqual.pdf")
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()
		
		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		
		result.output shouldNotContain "Trust tier:"
		result.statusCode shouldBe 0
	}
	
	test("trust tier appears in JSON output") {
		val input = tmpFile("jsontier.pdf")
		val qualifiedReport = sampleReport.copy(
			signatures = listOf(
				sampleReport.signatures.first().copy(
					trustTier = SignatureTrustTier.QUALIFIED,
				)
			)
		)
		coEvery { validationRepository.validateDocument(any()) } returns qualifiedReport.right()
		
		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))
		
		result.output shouldContain "\"trustTier\":\"QUALIFIED\""
		result.statusCode shouldBe 0
	}
	
	test("overall trust tier is shown in header for valid qualified document") {
		val input = tmpFile("overalltier.pdf")
		val qualifiedReport = sampleReport.copy(
			signatures = listOf(
				sampleReport.signatures.first().copy(
					trustTier = SignatureTrustTier.QUALIFIED_QSCD,
				)
			)
		)
		coEvery { validationRepository.validateDocument(any()) } returns qualifiedReport.right()
		
		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		
		val header = result.output.substringBefore("── Signature")
		header shouldContain "Trust tier:"
		header shouldContain "Qualified"
		result.statusCode shouldBe 0
	}
	
	test("overall trust tier is suppressed when document is indeterminate even if signature is qualified") {
		val input = tmpFile("indettier.pdf")
		val indeterminateReport = sampleReport.copy(
			overallResult = ValidationResult.INDETERMINATE,
			signatures = listOf(
				sampleReport.signatures.first().copy(
					indication = ValidationIndication.INDETERMINATE,
					trustTier = SignatureTrustTier.QUALIFIED,
				)
			)
		)
		coEvery { validationRepository.validateDocument(any()) } returns indeterminateReport.right()
		
		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		
		val header = result.output.substringBefore("── Signature")
		header shouldNotContain "Trust tier:"
		result.statusCode shouldBe 3
	}
	
	test("overall trust tier appears in JSON output for valid qualified document") {
		val input = tmpFile("jsonoverall.pdf")
		val qualifiedReport = sampleReport.copy(
			signatures = listOf(
				sampleReport.signatures.first().copy(
					trustTier = SignatureTrustTier.QUALIFIED_QSCD,
				)
			)
		)
		coEvery { validationRepository.validateDocument(any()) } returns qualifiedReport.right()
		
		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))
		
		result.output shouldContain "\"overallTrustTier\":\"QUALIFIED_QSCD\""
		result.statusCode shouldBe 0
	}

	test("certificate chain is summarised by default and fully dumped with --detailed") {
		val input = tmpFile("chain.pdf")
		val reportWithChain = sampleReport.copy(
			signatures = listOf(
				sampleReport.signatures.first().copy(
					certificate = sampleReport.signatures.first().certificate.copy(
						chain = listOf(
							CertificateChainLink(
								commonName = "Test",
								subjectDN = "CN=Test",
								selfSigned = false,
								trustedVia = emptyList(),
								details = listOf(
									CertificateDetailSection("Extensions", listOf(CertificateField("Custom Extension", "xyz"))),
								),
								der = byteArrayOf(1),
							),
							CertificateChainLink(
								commonName = "Root",
								subjectDN = "CN=Root",
								selfSigned = true,
								trustedVia = listOf(CertificateTrustSource.GlobalStore),
								details = emptyList(),
								der = byteArrayOf(2),
							),
						),
					),
				),
			),
		)
		coEvery { validationRepository.validateDocument(any()) } returns reportWithChain.right()

		val summary = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		summary.output shouldContain "Certificate chain:"
		summary.output shouldContain "Signing certificate: Test"
		summary.output shouldNotContain "Custom Extension"

		val detailed = Omnisign().test(listOf("validate", "-f", input.absolutePath, "--detailed"))
		detailed.output shouldContain "Custom Extension"
	}

	test("--detailed names each signature and timestamp by its DSS id, and the plain report names none") {
		val input = tmpFile("ids.pdf")
		val timestamp = TimestampValidationResult(
			timestampId = "ts-1",
			type = "Archive timestamp",
			indication = ValidationIndication.TOTAL_PASSED,
			productionTime = Instant.parse("2026-03-14T09:00:00Z"),
		)
		coEvery { validationRepository.validateDocument(any()) } returns
			sampleReport.copy(timestamps = listOf(timestamp)).right()

		/** The identifiers `validate` prints with the options [extra], in their order. */
		fun printedIds(vararg extra: String): List<String> =
			Omnisign().test(listOf("validate", "-f", input.absolutePath) + extra).stdout.lines()
				.filter { it.trimStart().startsWith("ID:") }
				.map { it.substringAfter("ID:").trim() }

		printedIds("--detailed") shouldBe listOf("sig-1", "ts-1")
		printedIds() shouldBe emptyList()
	}

	test("the report ends with one line break, whichever block comes last") {
		val input = tmpFile("endings.pdf")
		val reports = listOf(
			sampleReport,
			sampleReport.copy(overallResult = ValidationResult.NO_SIGNATURES, signatures = emptyList()),
			sampleReport.copy(tlWarnings = listOf(LocalizableText.Literal("Could not refresh 1 trusted list."))),
		)

		reports.forEach { report ->
			coEvery { validationRepository.validateDocument(any()) } returns report.right()

			val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

			result.stdout.lines().takeLast(2).map { it.isBlank() } shouldBe listOf(false, true)
		}
	}

	test("one blank line sets apart each block printed after the report") {
		val input = tmpFile("additions.pdf")
		val reportOut = File(tmpDir, "additions-report.xml").absolutePath
		val indeterminateTimestamp = TimestampValidationResult(
			timestampId = "ts-1",
			type = "Archive timestamp",
			indication = ValidationIndication.INDETERMINATE,
			productionTime = Instant.parse("2026-03-14T09:00:00Z"),
		)
		coEvery { validationRepository.validateDocument(any()) } returns
			withRawReport(sampleReport.copy(timestamps = listOf(indeterminateTimestamp))).right()

		val lines = Omnisign().test(
			listOf("validate", "-f", input.absolutePath, "--detailed", "--report-out", reportOut)
		).stdout.lines()

		listOf("── Configuration ──", "Note: timestamps", "📄 Raw report").forEach { block ->
			val start = lines.indexOfFirst { it.startsWith(block) }
			lines.subList(start - 2, start).map { it.isBlank() } shouldBe listOf(false, true)
		}
	}

	test("validate reports a timestamp password file it refuses as a configuration error") {
		val input = tmpFile("refused-password-file.pdf")
		val missing = File(tmpDir, "missing-timestamp-password").absolutePath

		val result = Omnisign().test(
			listOf("validate", "-f", input.absolutePath),
			envvars = mapOf("OMNISIGN_TIMESTAMP_PASSWORD_FILE" to missing)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: The file '$missing' named by " +
				"OMNISIGN_TIMESTAMP_PASSWORD_FILE does not exist."
	}

	test("a per-run validation policy keeps the global revocation and EU LOTL settings") {
		val input = tmpFile("policy-override.pdf")
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				validation = ValidationConfig(
					policyType = ValidationPolicyType.CUSTOM_FILE,
					checkRevocation = false,
					useEuLotl = false,
				),
			),
		)
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns sampleReport.right()

		val result = Omnisign().test(
			listOf("validate", "-f", input.absolutePath, "--validation-policy", "DEFAULT_ETSI", "--detailed")
		)

		result.statusCode shouldBe 0
		val validation = parameters.captured.resolvedConfig.shouldNotBeNull().validation
		validation.policyType shouldBe ValidationPolicyType.DEFAULT_ETSI
		validation.checkRevocation shouldBe false
		validation.useEuLotl shouldBe false
		result.stdout shouldContain "Revocation: Disabled"
		result.stdout shouldContain "EU LOTL: Disabled"
	}

	test("validate --detailed names a policy file only when the validation read it") {
		val stored = File(tmpDir, "stored-policy.xml").absolutePath
		val given = tmpFile("given-policy.xml").absolutePath
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

		/**
		 * Validate a document with [policyType] and [storedFile] stored and the options [extra], and return the
		 * policy line printed.
		 */
		fun policyLine(policyType: ValidationPolicyType, vararg extra: String, storedFile: String? = stored): String {
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
				global = defaultConfig.global.copy(
					validation = ValidationConfig(policyType = policyType, customPolicyPath = storedFile),
				),
			)
			val input = tmpFile("policy-line.pdf")
			val result = Omnisign().test(listOf("validate", "-f", input.absolutePath, "--detailed") + extra)
			result.statusCode shouldBe 0
			return result.stdout.lines().single { it.startsWith("Policy: ") }
		}

		val custom = ValidationPolicyType.CUSTOM_FILE
		val etsi = ValidationPolicyType.DEFAULT_ETSI
		policyLine(custom) shouldBe "Policy: CUSTOM_FILE ($stored)"
		policyLine(custom, storedFile = null) shouldBe "Policy: CUSTOM_FILE"
		policyLine(custom, "--validation-policy", "DEFAULT_ETSI") shouldBe "Policy: DEFAULT_ETSI"
		policyLine(etsi) shouldBe "Policy: DEFAULT_ETSI"
		policyLine(etsi, "-p", given) shouldBe "Policy: CUSTOM_FILE ($given)"
	}

	test("validate --profile naming a profile the configuration does not have fails and validates nothing") {
		val input = tmpFile("unknown-profile.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.right()
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns sampleReport.right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath, "--profile", "univeristy"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Profile 'univeristy' does not exist"
		parameters.isCaptured shouldBe false
	}

	test("validate --profile validates under the profile it names") {
		val input = tmpFile("known-profile.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.copy(
			profiles = mapOf("university" to ProfileConfig(name = "university")),
		).right()
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns sampleReport.right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath, "--profile", "university"))

		result.statusCode shouldBe 0
		parameters.captured.resolvedConfig.shouldNotBeNull().profileName shouldBe "university"
	}

	test("validate refuses an active profile the configuration does not have, and validates nothing") {
		val input = tmpFile("removed-profile.pdf")
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(activeProfile = "removed")
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns sampleReport.right()

		val result = Omnisign().test(listOf("validate", "-f", input.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Profile 'removed' does not exist"
		parameters.isCaptured shouldBe false
	}

	test("validate --json reports a profile the configuration does not have as JSON") {
		val input = tmpFile("unknown-profile-json.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.right()
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns sampleReport.right()

		val result = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath, "--profile", "univeristy"))

		result.statusCode shouldBe 1
		result.output shouldContain "\"success\":false"
		result.output shouldContain "Configuration Error: Profile 'univeristy' does not exist"
		parameters.isCaptured shouldBe false
	}

	test("validate refuses -L, -H and -E, which only sign takes, rather than ignoring them") {
		val file = tmpFile("signing-overrides.pdf")

		listOf(
			"-L" to "PADES_BASELINE_LTA",
			"--signature-level" to "PADES_BASELINE_LTA",
			"-H" to "SHA512",
			"--hash-algorithm" to "SHA512",
			"-E" to "ECDSA",
			"--encryption-algorithm" to "ECDSA",
		).forEach { (option, value) ->
			val result = Omnisign().test(listOf("validate", "-f", file.absolutePath, option, value))

			result.statusCode shouldBe 1
			result.stderr shouldContain "no such option $option"
		}
		coVerify(exactly = 0) { validationRepository.validateDocument(match { it.inputName == file.name }) }
	}

	test("validate leaves out the global custom trusted lists with --no-global-tls, and only then") {
		coEvery { configRepository.loadConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				validation = ValidationConfig(
					customTrustedLists = listOf(
						CustomTrustedListConfig(name = "global-test-tl", source = "https://tl.example/global.xml"),
					),
				),
			),
			profiles = mapOf(
				"university" to ProfileConfig(
					name = "university",
					validation = ValidationConfig(
						customTrustedLists = listOf(
							CustomTrustedListConfig(name = "university-tl", source = "https://tl.example/uni.xml"),
						),
					),
				),
			),
		).right()
		val parameters = slot<ValidationParameters>()
		coEvery { validationRepository.validateDocument(capture(parameters)) } returns sampleReport.right()

		/**
		 * Validate a document under the profile with the options [extra], and return the names of the custom
		 * trusted lists the validation was made with.
		 */
		fun trustedListsOfRun(vararg extra: String): List<String> {
			val input = tmpFile("trusted-lists.pdf")
			val arguments = listOf("validate", "-f", input.absolutePath, "--profile", "university")
			val result = Omnisign().test(arguments + extra)
			result.statusCode shouldBe 0
			return parameters.captured.resolvedConfig.shouldNotBeNull().validation.customTrustedLists.map { it.name }
		}

		trustedListsOfRun() shouldBe listOf("global-test-tl", "university-tl")
		trustedListsOfRun("--no-global-tls") shouldBe listOf("university-tl")
	}

	test("validate --detailed names each trusted list with its address, but not the credentials in the address") {
		val trustedLists = listOf(
			CustomTrustedListConfig(name = "secret-tl", source = "https://user:secret@host/path?key=token#x"),
			CustomTrustedListConfig(name = "plain-tl", source = "https://tl.example/global.xml"),
		)
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(validation = ValidationConfig(customTrustedLists = trustedLists)),
		)
		coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

		val result = Omnisign().test(
			listOf("validate", "-f", tmpFile("shown-lists.pdf").absolutePath, "--detailed")
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "• secret-tl (https://...@host/path?...)"
		result.stdout shouldContain "• plain-tl (https://tl.example/global.xml)"
		listOf("user:", "secret@", "token", "#x").forEach { result.output shouldNotContain it }
	}

	test("a document that is gone when it is read ends the command with status 1, its path and why, as JSON too") {
		val input = File(tmpDir, "gone.pdf")
		val message = "Cannot read file '${input.absolutePath}': No such file or directory"
		coEvery { configRepository.getCurrentConfig() } answers {
			input.delete()
			defaultConfig
		}

		input.createNewFile()
		val text = Omnisign().test(listOf("validate", "-f", input.absolutePath))
		input.createNewFile()
		val json = Omnisign().test(listOf("--json", "validate", "-f", input.absolutePath))

		text.statusCode shouldBe 1
		text.stdout shouldBe ""
		text.stderr shouldBe "❌ $message\n"
		json.statusCode shouldBe 1
		Json.parseToJsonElement(json.stdout).jsonObject.let { result ->
			result["success"] shouldBe JsonPrimitive(false)
			result.getValue("error").jsonObject["message"] shouldBe JsonPrimitive(message)
		}
	}
})
