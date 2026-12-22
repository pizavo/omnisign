package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.time.Instant

/**
 * Verifies how a [ValidationReport] whose dates the validation could not find crosses from the server to
 * the web app: the server writes each of them as `null` under its key, and the web app reads both a
 * `null` and an absent key as unknown, never as a date.
 */
class UnknownDateSerializationTest : FunSpec({

	val timestamp = TimestampValidationResult(
		timestampId = "ts-1",
		type = "Signature timestamp",
		indication = ValidationIndication.INDETERMINATE,
	)
	val report = ValidationReport(
		documentName = "undated.pdf",
		validationTime = Instant.parse("2026-03-28T12:00:00Z"),
		overallResult = ValidationResult.INDETERMINATE,
		signatures = listOf(
			SignatureValidationResult(
				signatureId = "sig-1",
				indication = ValidationIndication.INDETERMINATE,
				signedBy = "Alice",
				signatureLevel = "PAdES-BASELINE-B",
				certificate = CertificateInfo(subjectDN = "Alice", issuerDN = "Unknown", serialNumber = "Unknown"),
				timestamps = listOf(timestamp),
			),
		),
		timestamps = listOf(timestamp),
	)

	/** Writes a report as the server does, every key included. */
	val server = Json { encodeDefaults = true }

	/** Reads a report as the web app does. */
	val webApp = Json { ignoreUnknownKeys = true }

	test("the server writes null for a date it does not know, and the web app reads it back as unknown") {
		val text = server.encodeToString(report)

		val signature = server.parseToJsonElement(text).jsonObject.getValue("signatures").jsonArray.single().jsonObject
		val certificate = signature.getValue("certificate").jsonObject
		val stamp = signature.getValue("timestamps").jsonArray.single().jsonObject
		assertSoftly {
			signature["signatureTime"] shouldBe JsonNull
			certificate["validFrom"] shouldBe JsonNull
			certificate["validTo"] shouldBe JsonNull
			stamp["productionTime"] shouldBe JsonNull
			webApp.decodeFromString<ValidationReport>(text) shouldBe report
		}
	}

	test("the web app reads a report that lacks the key of an unknown date") {
		val written = server.encodeToJsonElement(ValidationReport.serializer(), report).jsonObject
		val signature = written.getValue("signatures").jsonArray.single().jsonObject
		val certificate = signature.getValue("certificate").jsonObject
		signature.keys + certificate.keys shouldContainAll listOf("signatureTime", "validFrom", "validTo")
		val sparse = JsonObject(
			signature - "signatureTime" + ("certificate" to JsonObject(certificate - "validFrom" - "validTo")),
		)

		webApp.decodeFromJsonElement(SignatureValidationResult.serializer(), sparse) shouldBe report.signatures.single()
	}

	test("a date the server knows still arrives as it was") {
		val time = Instant.parse("2026-03-28T11:00:00Z")
		val dated = report.signatures.single().copy(
			signatureTime = time,
			certificate = report.signatures.single().certificate.copy(validFrom = time, validTo = time),
			timestamps = listOf(timestamp.copy(productionTime = time)),
		)

		webApp.decodeFromString<SignatureValidationResult>(server.encodeToString(dated)) shouldBe dated
	}
})
