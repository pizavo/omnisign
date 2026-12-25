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
 * The DSS identifiers of the timestamps in this report, those of the signatures included, that passed and that
 * the trust policy does not reject.
 */
internal fun ValidationReport.passedTimestamps(): Set<String> = allTimestamps()
	.filter { it.indication == ValidationIndication.TOTAL_PASSED && !it.policyUntrusted }
	.map { it.timestampId }.toSet()

/**
 * This report with the verdicts of [rerun], the report on the same document in which what the trust policy
 * rejects is not trusted, its timestamps prove nothing and the OCSP answers that do not count are left out.
 * A [rejected] timestamp keeps the result, the mark and the message it has here; every signature and every
 * other timestamp takes the result it has in [rerun].
 *
 * A verdict only ever becomes stricter: a signature or timestamp whose result would be a better one in
 * [rerun] keeps the one it has here. DSS holds a rejected timestamp against a signature too, for example
 * when it is older than the signing certificate, and distrusting the timestamp does not clear that up. The
 * revocation data of such a signature still comes from [rerun], where a rejected timestamp seals none of it.
 *
 * A signature whose indication or sub-indication changes says so first of its errors, because DSS's own
 * messages only say what the signature lacks then, not that the document has a timestamp which would have
 * proven it, a trusted certificate that must not vouch for it, or an OCSP answer that must not count. An
 * [unvouched] timestamp always says why it is distrusted, and is marked when a custom policy lets it pass
 * all the same, since it proves nothing. What an OCSP answer was left out for warns of it even when its
 * result stays the same.
 *
 * @param rejected The timestamps whose authority is not trusted for timestamping (see [rejectedTimestamps]).
 * @param unvouched The signatures, timestamps and revocation data that only a certificate which is no
 *   authority vouches for (see [vouchedForByNonAuthority]).
 * @param withoutAnswer The signatures and timestamps that rest on a certificate about which an OCSP answer
 *   does not count (see [refusedOcspAnswers] and [withAnswersOfRevokedResponders]).
 * @throws NoSuchElementException When [rerun] lacks a signature or an accepted timestamp of this report,
 *   which would otherwise keep a verdict that may rest on a rejected timestamp.
 */
internal fun ValidationReport.underTrustPolicy(
	rejected: Set<String>,
	unvouched: Set<String>,
	withoutAnswer: Set<String>,
	rerun: ValidationReport,
): ValidationReport {
	val rerunSignatures = rerun.signatures.associateBy { it.signatureId }
	val rerunTimestamps = rerun.allTimestamps().associateBy { it.timestampId }
	val losesTimestamps = rejected.isNotEmpty() || allTimestamps().any { it.timestampId in unvouched }
	val noAnswer = LocalizableText.of(MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED)

	/** The result [timestamp] takes. */
	fun judged(timestamp: TimestampValidationResult): TimestampValidationResult {
		if (timestamp.timestampId in rejected) return timestamp
		val other = rerunTimestamps.getValue(timestamp.timestampId)
		val stricter = if (other.strictness >= timestamp.strictness) other else timestamp
		val changed = stricter.indication != timestamp.indication || stricter.subIndication != timestamp.subIndication
		val result = when {
			timestamp.timestampId !in withoutAnswer -> stricter
			changed -> stricter.copy(errors = listOf(noAnswer) + stricter.errors)
			else -> stricter.copy(warnings = listOf(noAnswer) + stricter.warnings)
		}
		if (timestamp.timestampId !in unvouched) return result
		return result.copy(
			errors = listOf(LocalizableText.of(MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY)) + result.errors,
			policyUntrusted = result.policyUntrusted || result.indication == ValidationIndication.TOTAL_PASSED,
		)
	}

	/** Why the result of [signature] changes: for its own certificate, a timestamp it loses, or an OCSP answer. */
	fun reasons(signature: SignatureValidationResult): List<LocalizableText> {
		val lostTrust = when {
			signature.signatureId in unvouched -> MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY
			losesTimestamps -> MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF
			unvouched.isNotEmpty() -> MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY
			else -> null
		}?.let { LocalizableText.of(it) }
		return listOfNotNull(lostTrust, noAnswer.takeIf { lostTrust == null || signature.signatureId in withoutAnswer })
	}

	/** The result [signature] takes. */
	fun judged(signature: SignatureValidationResult): SignatureValidationResult {
		val other = rerunSignatures.getValue(signature.signatureId)
		val result = if (other.strictness >= signature.strictness) {
			other
		} else {
			signature.copy(revocations = other.revocations)
		}
		val changed = result.indication != signature.indication || result.subIndication != signature.subIndication
		val warned = !changed && signature.signatureId in withoutAnswer
		return result.copy(
			errors = if (changed) reasons(signature) + result.errors else result.errors,
			warnings = if (warned) listOf(noAnswer) + result.warnings else result.warnings,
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

/** How strict the verdict on this signature is (see [strictnessOf]). */
private val SignatureValidationResult.strictness: Int get() = strictnessOf(indication, policyUntrusted)

/** How strict the verdict on this timestamp is (see [strictnessOf]). */
private val TimestampValidationResult.strictness: Int get() = strictnessOf(indication, policyUntrusted)

/** How strict a verdict [indication] is, from a pass up to a failure; a [distrusted] pass is stricter than one. */
private fun strictnessOf(indication: ValidationIndication, distrusted: Boolean): Int = when (indication) {
	ValidationIndication.TOTAL_PASSED -> if (distrusted) 1 else 0
	ValidationIndication.INDETERMINATE -> 2
	ValidationIndication.TOTAL_FAILED -> 3
}
