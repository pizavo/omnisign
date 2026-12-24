package cz.pizavo.omnisign.domain.model.result

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies when an [ArchivingResult] falls short of the level asked for: by the level it reached when that
 * is known, and by what the extension says of it when it is not.
 */
class ArchivingResultTest : FunSpec({

	/** The result of an extension that reached [achieved], with the messages [warnings]. */
	fun result(achieved: SignatureLevel?, vararg warnings: LocalizableText) = ArchivingResult(
		outputBytes = byteArrayOf(1),
		outputName = "contract.pdf",
		newSignatureLevel = (achieved ?: SignatureLevel.PADES_BASELINE_LTA).name,
		annotatedWarnings = warnings.map { AnnotatedWarning(it) },
		achievedLevel = achieved,
	)

	val other = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate")

	test("an extension falls short of every level above the one it reached and of no other, whatever it warns of") {
		SignatureLevel.entries.forEach { reached ->
			SignatureLevel.entries.filter { result(reached, other).fallsShortOf(it) } shouldBe
				SignatureLevel.entries.drop(reached.ordinal + 1)
		}
	}

	test("a document whose signatures have no baseline level falls short only when the extension says so") {
		val unconfirmed = LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, "PADES_BASELINE_LTA")

		result(null, other).levelShortfall.shouldBeNull()
		SignatureLevel.entries.forEach { result(null, other).fallsShortOf(it).shouldBeFalse() }
		result(null, other, unconfirmed).levelShortfall shouldBe unconfirmed
		SignatureLevel.entries.filter { result(null, other, unconfirmed).fallsShortOf(it) } shouldBe
			SignatureLevel.entries
	}
})
