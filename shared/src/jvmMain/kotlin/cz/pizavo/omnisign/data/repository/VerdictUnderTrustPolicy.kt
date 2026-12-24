package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult

/**
 * The overall result of a document with [signatures]: VALID only when every signature passed *and* none was
 * downgraded by the per-reference trust policy ([SignatureValidationResult.policyUntrusted]). A document
 * without signatures is [ValidationResult.NO_SIGNATURES] rather than VALID, because "every signature
 * passed" holds for it without proving anything.
 */
internal fun overallResultOf(signatures: List<SignatureValidationResult>): ValidationResult = when {
	signatures.isEmpty() -> ValidationResult.NO_SIGNATURES
	signatures.all { it.indication == ValidationIndication.TOTAL_PASSED } &&
		signatures.none { it.policyUntrusted } -> ValidationResult.VALID
	signatures.any { it.indication == ValidationIndication.TOTAL_FAILED } -> ValidationResult.INVALID
	else -> ValidationResult.INDETERMINATE
}

/**
 * The DSS identifiers of the timestamps in this report, those of the signatures included, that the trust
 * policy rejects ([TimestampValidationResult.policyUntrusted]).
 */
internal fun ValidationReport.rejectedTimestamps(): Set<String> =
	allTimestamps().filter { it.policyUntrusted }.map { it.timestampId }.toSet()

/**
 * This report with the verdicts of [rerun], the report on the same document in which the [rejected]
 * timestamps prove nothing. A rejected timestamp keeps the result, the mark and the message it has here;
 * every signature and every other timestamp takes the result it has in [rerun].
 *
 * A verdict only ever becomes stricter: a signature or timestamp whose indication [rerun] raises keeps the
 * one it has here. DSS holds a rejected timestamp against a signature too, for example when it is older
 * than the signing certificate, and distrusting the timestamp does not clear that up. The revocation data
 * of such a signature still comes from [rerun], where a rejected timestamp seals none of it.
 *
 * A signature whose indication or sub-indication changes says so first of its errors, because DSS's own
 * messages only say what the signature lacks then, not that the document has a timestamp which would have
 * proven it.
 *
 * @throws NoSuchElementException When [rerun] lacks a signature or an accepted timestamp of this report,
 *   which would otherwise keep a verdict that may rest on a rejected timestamp.
 */
internal fun ValidationReport.underTrustPolicy(rejected: Set<String>, rerun: ValidationReport): ValidationReport {
	val rerunSignatures = rerun.signatures.associateBy { it.signatureId }
	val rerunTimestamps = rerun.allTimestamps().associateBy { it.timestampId }

	/** The result [timestamp] takes. */
	fun judged(timestamp: TimestampValidationResult): TimestampValidationResult =
		if (timestamp.timestampId in rejected) {
			timestamp
		} else {
			rerunTimestamps.getValue(timestamp.timestampId)
				.takeIf { it.indication.strictness >= timestamp.indication.strictness }
				?: timestamp
		}

	/** The result [signature] takes. */
	fun judged(signature: SignatureValidationResult): SignatureValidationResult {
		val other = rerunSignatures.getValue(signature.signatureId)
		val result = if (other.indication.strictness >= signature.indication.strictness) {
			other
		} else {
			signature.copy(revocations = other.revocations)
		}
		val changed = result.indication != signature.indication || result.subIndication != signature.subIndication
		return result.copy(
			errors = if (changed) {
				listOf(LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)) + result.errors
			} else {
				result.errors
			},
			timestamps = signature.timestamps.map(::judged),
		)
	}

	val judgedSignatures = signatures.map(::judged)
	return copy(
		overallResult = overallResultOf(judgedSignatures),
		signatures = judgedSignatures,
		timestamps = timestamps.map(::judged),
		notices = (notices + rerun.notices).distinct(),
	)
}

/** Every timestamp of this report, those of its signatures included. */
private fun ValidationReport.allTimestamps(): List<TimestampValidationResult> =
	timestamps + signatures.flatMap { it.timestamps }

/** How strict a verdict this indication is, the lowest for a pass and the highest for a failure. */
private val ValidationIndication.strictness: Int
	get() = when (this) {
		ValidationIndication.TOTAL_PASSED -> 0
		ValidationIndication.INDETERMINATE -> 1
		ValidationIndication.TOTAL_FAILED -> 2
	}
