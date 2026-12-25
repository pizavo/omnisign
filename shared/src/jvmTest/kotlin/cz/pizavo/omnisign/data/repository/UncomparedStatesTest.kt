package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import eu.europa.esig.dss.detailedreport.DetailedReport
import eu.europa.esig.dss.detailedreport.jaxb.XmlBasicBuildingBlocks
import eu.europa.esig.dss.detailedreport.jaxb.XmlConstraint
import eu.europa.esig.dss.detailedreport.jaxb.XmlFC
import eu.europa.esig.dss.detailedreport.jaxb.XmlMessage
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Instant

/**
 * Verifies that the message about a signature or a timestamp that could not be compared takes the place of what DSS
 * says of the number of pages, whatever the validation policy makes of that.
 */
class UncomparedStatesTest : FunSpec({

	val claim = "The number of pages differs!"
	val message = LocalizableText.of(MessageKey.VALIDATION_STATE_NOT_COMPARED)
	val other = LocalizableText.Literal("Something else")

	/** A message of DSS with [text], as the answer to the question with [key]. */
	fun message(text: String, key: String = "X") = XmlMessage().apply { this.key = key; value = text }

	/** What DSS found out of one signature, where [answer] puts its answer about the number of pages. */
	fun details(answer: XmlConstraint.() -> Unit): DetailedReport {
		val pages = XmlConstraint().apply { name = message("Are there as many pages?", "BBB_FC_DSFREAP") }.apply(answer)
		val before = XmlConstraint().apply { name = message("Is it a signature?"); error = message("It is none") }
		val blocks = XmlBasicBuildingBlocks().apply {
			fc = XmlFC().apply { constraint.addAll(listOf(before, pages)) }
		}
		return mockk {
			every { getBasicBuildingBlockById(any()) } returns blocks
			every { getBasicBuildingBlockById("unknown") } returns null
		}
	}

	/** A signature with [id], these texts and [timestamps]. */
	fun signature(
		id: String,
		errors: List<LocalizableText> = emptyList(),
		warnings: List<LocalizableText> = emptyList(),
		infos: List<String> = emptyList(),
		timestamps: List<TimestampValidationResult> = emptyList(),
	) = SignatureValidationResult(
		signatureId = id, indication = ValidationIndication.TOTAL_FAILED, errors = errors, warnings = warnings,
		infos = infos, signedBy = "Signer", signatureLevel = "PAdES-BASELINE-B",
		certificate = CertificateInfo("CN=Signer", "CN=Root", "1"), timestamps = timestamps,
	)

	/** A timestamp with [id] that has [errors]. */
	fun timestamp(id: String, errors: List<LocalizableText> = emptyList()) = TimestampValidationResult(
		timestampId = id, type = "Archive timestamp", indication = ValidationIndication.TOTAL_FAILED, errors = errors,
	)

	/** A report on [signatures] and [timestamps]. */
	fun report(
		signatures: List<SignatureValidationResult>,
		timestamps: List<TimestampValidationResult> = emptyList(),
	) = ValidationReport("a.pdf", Instant.fromEpochSeconds(0), ValidationResult.INVALID, signatures, timestamps)

	val asError = LocalizableText.Literal(claim)

	test("the message is an error, a warning or nothing DSS says at all, as the policy has it") {
		mapOf(
			"an error" to Triple(
				details { error = message(claim) },
				signature("a", errors = listOf(other, asError), warnings = listOf(other), infos = listOf("Info")),
				signature("a", errors = listOf(other, message), warnings = listOf(other), infos = listOf("Info")),
			),
			"a warning" to Triple(
				details { warning = message(claim) },
				signature("a", errors = listOf(other), warnings = listOf(asError, other)),
				signature("a", errors = listOf(other), warnings = listOf(message, other)),
			),
			"an information" to Triple(
				details { info = message(claim) },
				signature("a", warnings = listOf(other), infos = listOf(claim, "Info")),
				signature("a", warnings = listOf(other, message), infos = listOf("Info")),
			),
			"no answer" to Triple(
				details {}, signature("a", errors = listOf(other)),
				signature("a", errors = listOf(other), warnings = listOf(message)),
			),
			"not even known" to Triple(
				details { error = message(claim) }, signature("unknown", errors = listOf(asError)),
				signature("unknown", errors = listOf(asError), warnings = listOf(message)),
			),
		).forEach { (what, case) ->
			val (details, before, after) = case
			withClue(what) {
				report(listOf(before)).withUncompared(setOf("a", "unknown"), details) shouldBe report(listOf(after))
			}
		}
	}

	test("timestamps get the message too, on their own and below a signature, and nothing else does") {
		val details = details { error = message(claim) }
		val before = report(
			listOf(
				signature("a", errors = listOf(asError), timestamps = listOf(timestamp("t", listOf(asError)))),
				signature("b", errors = listOf(asError), timestamps = listOf(timestamp("u", listOf(asError)))),
			),
			listOf(timestamp("t", listOf(asError)), timestamp("u", listOf(asError))),
		)

		before.withUncompared(setOf("b", "t"), details) shouldBe report(
			listOf(
				signature("a", errors = listOf(asError), timestamps = listOf(timestamp("t", listOf(message)))),
				signature("b", errors = listOf(message), timestamps = listOf(timestamp("u", listOf(asError)))),
			),
			listOf(timestamp("t", listOf(message)), timestamp("u", listOf(asError))),
		)
		before.withUncompared(emptySet(), details) shouldBeSameInstanceAs before
	}
})
