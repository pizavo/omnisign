package cz.pizavo.omnisign.domain.model.result

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies what a [SigningResult] tells of the level its signature reached: which one it is, whether it is
 * below the level asked for, and which of its warnings says so.
 */
class SigningResultTest : FunSpec({

	/** A result whose signature reached the level named [level], with the messages [warnings]. */
	fun result(level: String, vararg warnings: LocalizableText) = SigningResult(
		outputBytes = byteArrayOf(1),
		outputName = "contract.pdf",
		signatureId = "S-1",
		signatureLevel = level,
		annotatedWarnings = warnings.map { AnnotatedWarning(it) },
	)

	test("a level is typed by its name, and falls short of every level above it and of no other") {
		SignatureLevel.entries.forEach { reached ->
			val result = result(reached.name)

			result.achievedLevel shouldBe reached
			SignatureLevel.entries.filter { result.fallsShortOf(it) } shouldBe
				SignatureLevel.entries.drop(reached.ordinal + 1)
		}
	}

	test("a level that is not known falls short of every level, as does one this app does not know") {
		listOf(SigningResult.UNKNOWN_LEVEL, "PADES_BASELINE_X").forEach { level ->
			result(level).achievedLevel.shouldBeNull()
			SignatureLevel.entries.filter { result(level).fallsShortOf(it) } shouldBe SignatureLevel.entries
		}
	}

	test("each message about a level that was not reached is found among the warnings, and no other is") {
		val other = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate")
		val literal = LocalizableText.Literal("A message DSS worded")
		listOf(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING, "PADES_BASELINE_T", "PADES_BASELINE_LT",
			),
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED, "1 certificate", "PADES_BASELINE_T", "PADES_BASELINE_LT",
			),
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_ISSUER_MISSING, "Alice", "PADES_BASELINE_T", "PADES_BASELINE_LT",
			),
			LocalizableText.of(MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING, "PADES_BASELINE_LT", "PADES_BASELINE_LTA"),
			LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, "PADES_BASELINE_B"),
		).forEach { shortfall ->
			result("PADES_BASELINE_T", other, literal, shortfall).levelShortfall shouldBe shortfall
		}
		result("PADES_BASELINE_T", other, literal).levelShortfall.shouldBeNull()
	}
})
