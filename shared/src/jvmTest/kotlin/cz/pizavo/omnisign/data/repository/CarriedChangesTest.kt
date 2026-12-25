package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.CarriedPart
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

/**
 * Verifies that the warnings about changed attachments and scripts come to the signatures and timestamps after which
 * these were changed, behind the warnings they have already.
 */
class CarriedChangesTest : FunSpec({

	val other = LocalizableText.Literal("Something else")
	val attachments = LocalizableText.of(MessageKey.VALIDATION_ATTACHMENTS_CHANGED)
	val scripts = LocalizableText.of(MessageKey.VALIDATION_SCRIPTS_CHANGED)

	/** A timestamp with [id] and [warnings]. */
	fun timestamp(id: String, vararg warnings: LocalizableText) = TimestampValidationResult(
		timestampId = id, type = "Archive timestamp", indication = ValidationIndication.TOTAL_PASSED,
		warnings = warnings.toList(),
	)

	/** A signature with [id], [warnings] and [timestamps]. */
	fun signature(id: String, timestamps: List<TimestampValidationResult>, vararg warnings: LocalizableText) =
		SignatureValidationResult(
			signatureId = id, indication = ValidationIndication.TOTAL_PASSED, warnings = warnings.toList(),
			signedBy = "Signer", signatureLevel = "PAdES-BASELINE-B",
			certificate = CertificateInfo("CN=Signer", "CN=Root", "1"), timestamps = timestamps,
		)

	/** A report on [signatures] and [timestamps]. */
	fun report(signatures: List<SignatureValidationResult>, vararg timestamps: TimestampValidationResult) =
		ValidationReport(
			"a.pdf", Instant.fromEpochSeconds(0), ValidationResult.VALID, signatures, timestamps.toList(),
		)

	val report = report(
		listOf(signature("a", listOf(timestamp("t", other)), other), signature("b", listOf(timestamp("u")))),
		timestamp("v"), timestamp("w", other),
	)

	test("each signature and timestamp gets the warnings on what changed after it") {
		val changes = mapOf(
			"a" to setOf(CarriedPart.SCRIPTS, CarriedPart.ATTACHMENTS), "u" to setOf(CarriedPart.ATTACHMENTS),
			"w" to setOf(CarriedPart.SCRIPTS), "elsewhere" to setOf(CarriedPart.SCRIPTS),
		)

		report.withCarriedChanges(changes) shouldBe report(
			listOf(
				signature("a", listOf(timestamp("t", other)), other, attachments, scripts),
				signature("b", listOf(timestamp("u", attachments))),
			),
			timestamp("v"), timestamp("w", other, scripts),
		)
	}

	test("a report stays as it is when nothing changed") {
		report.withCarriedChanges(emptyMap()) shouldBe report
	}
})
