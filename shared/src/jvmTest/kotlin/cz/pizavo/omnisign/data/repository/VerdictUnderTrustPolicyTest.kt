package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.RevocationInfo
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

/**
 * Verifies how [underTrustPolicy] joins the report on a document with the one in which its rejected
 * timestamps prove nothing: which result each signature and timestamp takes, that none becomes more
 * lenient, and what the overall result is then. [RejectedTimestampVerdictTest] checks the same on real
 * documents.
 */
class VerdictUnderTrustPolicyTest : FunSpec({

	val passed = ValidationIndication.TOTAL_PASSED
	val undetermined = ValidationIndication.INDETERMINATE
	val failed = ValidationIndication.TOTAL_FAILED
	val noProof = LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)
	val noAuthority = LocalizableText.of(MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY)
	val noAnswer = LocalizableText.of(MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED)

	/** The timestamp [id] with the result [indication], whose errors are [errors]. */
	fun timestamp(
		id: String,
		indication: ValidationIndication = passed,
		rejected: Boolean = false,
		vararg errors: String,
	) = TimestampValidationResult(
		timestampId = id,
		type = "Document timestamp",
		indication = indication,
		errors = errors.map { LocalizableText.Literal(it) },
		policyUntrusted = rejected,
	)

	/** The signature [id] with the result [indication] and [subIndication], whose errors are [errors]. */
	fun signature(
		id: String,
		indication: ValidationIndication = passed,
		subIndication: String? = null,
		timestamps: List<TimestampValidationResult> = emptyList(),
		vararg errors: String,
	) = SignatureValidationResult(
		signatureId = id,
		indication = indication,
		subIndication = subIndication,
		errors = errors.map { LocalizableText.Literal(it) },
		signedBy = "Signer",
		signatureLevel = "PAdES-BASELINE-T",
		certificate = CertificateInfo("CN=Signer", "CN=CA", "1", null, null),
		timestamps = timestamps,
	)

	/** The report on a document with [signatures] and the document timestamps [timestamps]. */
	fun report(
		signatures: List<SignatureValidationResult>,
		timestamps: List<TimestampValidationResult> = emptyList(),
		notices: List<String> = emptyList(),
	) = ValidationReport(
		documentName = "document.pdf",
		validationTime = Instant.parse("2026-12-24T12:00:00Z"),
		overallResult = overallResultOf(signatures),
		signatures = signatures,
		timestamps = timestamps,
		notices = notices.map { LocalizableText.Literal(it) },
	)

	test("a document is valid only when every signature passed and none is distrusted") {
		val distrusted = signature("s").copy(policyUntrusted = true)

		overallResultOf(emptyList()) shouldBe ValidationResult.NO_SIGNATURES
		overallResultOf(listOf(signature("a"), signature("b"))) shouldBe ValidationResult.VALID
		overallResultOf(listOf(signature("a"), distrusted)) shouldBe ValidationResult.INDETERMINATE
		overallResultOf(listOf(signature("a"), signature("b", undetermined))) shouldBe ValidationResult.INDETERMINATE
		overallResultOf(listOf(signature("a", undetermined), signature("b", failed))) shouldBe ValidationResult.INVALID
	}

	test("the rejected timestamps are those of the signatures and of the document that the policy distrusts") {
		report(
			signatures = listOf(signature("s", timestamps = listOf(timestamp("a", rejected = true), timestamp("b")))),
			timestamps = listOf(timestamp("c"), timestamp("d", rejected = true)),
		).rejectedTimestamps() shouldBe setOf("a", "d")
	}

	test("the passed timestamps are those of the signatures and of the document that nothing speaks against") {
		val failed = timestamp("c", ValidationIndication.TOTAL_FAILED)
		val doubted = timestamp("d", ValidationIndication.INDETERMINATE)

		report(
			signatures = listOf(signature("s", timestamps = listOf(timestamp("a", rejected = true), timestamp("b")))),
			timestamps = listOf(failed, doubted, timestamp("e")),
		).passedTimestamps() shouldBe setOf("b", "e")
	}

	test("a signature the rejected timestamp alone proved takes the stricter result and says why first") {
		val first = report(listOf(signature("a"), signature("b")))
		val rerun = report(listOf(signature("b"), signature("a", undetermined, "NO_POE", errors = arrayOf("Expired"))))

		val merged = first.underTrustPolicy(setOf("t"), emptySet(), emptySet(), rerun)

		merged.signatures.map { it.signatureId } shouldBe listOf("a", "b")
		merged.signatures.first() shouldBe
			rerun.signatures.last().copy(errors = listOf(noProof, LocalizableText.Literal("Expired")))
		merged.signatures.last().errors.shouldBeEmpty()
		merged.overallResult shouldBe ValidationResult.INDETERMINATE
	}

	test("a signature that did not pass anyway says why its reason changed, and only then") {
		val first = report(listOf(signature("a", undetermined, "REVOKED"), signature("b", undetermined, "EXPIRED")))
		val rerun = report(listOf(signature("a", undetermined, "REVOKED"), signature("b", undetermined, "NO_POE")))

		val merged = first.underTrustPolicy(setOf("t"), emptySet(), emptySet(), rerun)

		merged.signatures.map { it.subIndication } shouldBe listOf("REVOKED", "NO_POE")
		merged.signatures.map { it.errors } shouldBe listOf(emptyList(), listOf(noProof))
	}

	test("no signature and no timestamp gets a more lenient result") {
		listOf(undetermined to passed, failed to undetermined, failed to passed).forEach { (strict, lenient) ->
			val first = report(
				listOf(signature("s", strict, "A", errors = arrayOf("Why"))),
				listOf(timestamp("t", strict, errors = arrayOf("Why"))),
			)
			val rerun = report(listOf(signature("s", lenient)), listOf(timestamp("t", lenient)))

			first.underTrustPolicy(setOf("rejected"), emptySet(), emptySet(), rerun) shouldBe first
		}
	}

	test("a signature that keeps the stricter result takes what is said of its revocation data from the rerun") {
		/** The revocation data of a signature, which a timestamp seals when [sealed]. */
		fun revocations(sealed: Boolean) = listOf(
			RevocationInfo(
				method = "CRL",
				status = "GOOD",
				revoked = false,
				embedded = true,
				sealedByTimestamp = sealed,
				origin = "DSS_DICTIONARY",
			),
		)
		val first = report(listOf(signature("s", failed).copy(revocations = revocations(sealed = true))))
		val rerun = report(listOf(signature("s", undetermined).copy(revocations = revocations(sealed = false))))

		first.underTrustPolicy(setOf("rejected"), emptySet(), emptySet(), rerun).signatures.single() shouldBe
			signature("s", failed).copy(revocations = revocations(sealed = false))
	}

	test("a rejected timestamp keeps its result, and the others take the one they have without it") {
		val rejected = timestamp("r", passed, rejected = true, "Distrusted")
		val unproven = timestamp("c", undetermined, errors = arrayOf("Not proven"))
		val first = report(
			listOf(signature("s", timestamps = listOf(timestamp("a"), rejected))),
			listOf(rejected, timestamp("b"), timestamp("c", undetermined)),
		)
		val rerun = report(
			listOf(signature("s", timestamps = listOf(timestamp("a", undetermined), timestamp("r", undetermined)))),
			listOf(timestamp("r", undetermined), timestamp("b", failed), unproven),
		)

		val merged = first.underTrustPolicy(setOf("r"), emptySet(), emptySet(), rerun)

		merged.signatures.single().timestamps shouldBe listOf(timestamp("a", undetermined), rejected)
		merged.timestamps shouldBe listOf(rejected, timestamp("b", failed), unproven)
		merged.overallResult shouldBe ValidationResult.VALID
	}

	test("a signature only a certificate that is no authority vouches for takes the stricter result and says why") {
		val first = report(listOf(signature("s").copy(policyUntrusted = true)), listOf(timestamp("t", rejected = true)))
		val rerun = report(
			listOf(signature("s", undetermined, "NO_CERTIFICATE_CHAIN_FOUND", errors = arrayOf("No chain"))),
			listOf(timestamp("t", undetermined)),
		)

		first.underTrustPolicy(setOf("t"), setOf("s"), emptySet(), rerun).signatures.single() shouldBe
			rerun.signatures.single().copy(errors = listOf(noAuthority, LocalizableText.Literal("No chain")))
	}

	test("a signature that loses only its revocation data says that no authority vouches for that") {
		val first = report(listOf(signature("s")))
		val rerun = report(listOf(signature("s", undetermined, "TRY_LATER")))

		first.underTrustPolicy(emptySet(), setOf("r"), emptySet(), rerun).signatures.single().errors shouldBe
			listOf(noAuthority)
	}

	test("a signature that loses a timestamp only a certificate that is no authority vouches for says so") {
		val first = report(listOf(signature("s", timestamps = listOf(timestamp("t")))))
		val rerun = report(listOf(signature("s", undetermined, "NO_POE", listOf(timestamp("t", undetermined)))))

		val merged = first.underTrustPolicy(emptySet(), setOf("t"), emptySet(), rerun).signatures.single()

		merged.errors shouldBe listOf(noProof)
		merged.timestamps.single() shouldBe timestamp("t", undetermined).copy(errors = listOf(noAuthority))
	}

	test("a timestamp only a certificate that is no authority vouches for is marked when it passes all the same") {
		val first = report(
			listOf(signature("s")),
			listOf(timestamp("p"), timestamp("f", failed, errors = arrayOf("Broken"))),
		)
		val rerun = report(listOf(signature("s")), listOf(timestamp("p"), timestamp("f")))

		first.underTrustPolicy(emptySet(), setOf("p", "f"), emptySet(), rerun).timestamps shouldBe listOf(
			timestamp("p", rejected = true).copy(errors = listOf(noAuthority)),
			timestamp("f", failed).copy(errors = listOf(noAuthority, LocalizableText.Literal("Broken"))),
		)
	}

	test("a distrusted pass is stricter than a pass and more lenient than any other result") {
		val distrusted = signature("s").copy(policyUntrusted = true)

		listOf(distrusted to signature("s"), signature("s", undetermined) to distrusted).forEach { (strict, lenient) ->
			report(listOf(strict)).underTrustPolicy(emptySet(), setOf("r"), emptySet(), report(listOf(lenient)))
				.signatures.single().policyUntrusted shouldBe strict.policyUntrusted
			report(listOf(lenient)).underTrustPolicy(emptySet(), setOf("r"), emptySet(), report(listOf(strict)))
				.signatures.single().policyUntrusted shouldBe strict.policyUntrusted
		}
	}

	test("a signature or timestamp that rests on an answer that does not count says so, first when it changes") {
		val why = arrayOf("Why")
		val first = report(
			listOf(signature("a", timestamps = listOf(timestamp("t")))),
			listOf(timestamp("d"), timestamp("e")),
		)
		val rerun = report(
			listOf(signature("a", undetermined, "TRY_LATER", listOf(timestamp("t", undetermined, errors = why)), *why)),
			listOf(timestamp("d", undetermined, errors = why), timestamp("e")),
		)

		val merged = first.underTrustPolicy(emptySet(), emptySet(), setOf("a", "t", "e"), rerun)

		val signature = merged.signatures.single()
		signature.errors shouldBe listOf(noAnswer, LocalizableText.Literal("Why"))
		signature.warnings.shouldBeEmpty()
		signature.timestamps.single().errors shouldBe listOf(noAnswer, LocalizableText.Literal("Why"))
		merged.timestamps shouldBe
			listOf(rerun.timestamps.first(), timestamp("e").copy(warnings = listOf(noAnswer)))
	}

	test("a result that stays the same without the answer only warns of it") {
		val warning = listOf(LocalizableText.Literal("Note"))
		val first = report(listOf(signature("a").copy(warnings = warning), signature("b").copy(warnings = warning)))

		val merged = first.underTrustPolicy(emptySet(), emptySet(), setOf("a"), first)

		merged.signatures.map { it.warnings } shouldBe listOf(listOf(noAnswer) + warning, warning)
		merged.signatures.flatMap { it.errors }.shouldBeEmpty()
	}

	test("a signature that loses an answer names it beside the trust it loses, and alone when it loses no trust") {
		val first = report(listOf(signature("a"), signature("b")))
		val rerun = report(listOf(signature("a", undetermined, "NO_POE"), signature("b", undetermined, "NO_POE")))

		/** The errors of both signatures when the first of them loses an answer. */
		fun errors(rejected: Set<String>, unvouched: Set<String>): List<List<LocalizableText>> =
			first.underTrustPolicy(rejected, unvouched, setOf("a"), rerun).signatures.map { it.errors }

		errors(setOf("t"), emptySet()) shouldBe listOf(listOf(noProof, noAnswer), listOf(noProof))
		errors(emptySet(), setOf("r")) shouldBe listOf(listOf(noAuthority, noAnswer), listOf(noAuthority))
		errors(emptySet(), emptySet()) shouldBe listOf(listOf(noAnswer), listOf(noAnswer))
	}

	test("the notices of both reports are kept, each once") {
		val first = report(listOf(signature("s")), notices = listOf("Both", "First"))
		val rerun = report(listOf(signature("s")), notices = listOf("Both", "Second"))

		first.underTrustPolicy(setOf("t"), emptySet(), emptySet(), rerun).notices shouldBe
			listOf("Both", "First", "Second").map { LocalizableText.Literal(it) }
	}

	test("a signature or a timestamp the second report lacks keeps no result that may rest on a rejected one") {
		val empty = report(emptyList())

		shouldThrow<NoSuchElementException> {
			report(listOf(signature("s"))).underTrustPolicy(setOf("t"), emptySet(), emptySet(), empty)
		}
		shouldThrow<NoSuchElementException> {
			report(emptyList(), listOf(timestamp("a"))).underTrustPolicy(setOf("t"), emptySet(), emptySet(), empty)
		}
	}
})
