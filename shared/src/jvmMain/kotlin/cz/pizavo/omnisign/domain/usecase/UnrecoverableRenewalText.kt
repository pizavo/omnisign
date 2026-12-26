package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.shownInReport

/**
 * Why nothing can be done for a document any more, as its [assessment] found: whose signing certificate expired too
 * soon and when, so that the reader can see whom to ask and how long ago the chance was lost.
 */
internal fun unrecoverableMessage(assessment: RenewalAssessment): String = when (assessment.reason) {
	RenewalReason.BELOW_LT ->
		"${expiredCertificates(assessment)} before revocation data was embedded, so this document can no longer " +
			"reach ${SignatureLevel.PADES_BASELINE_LT.name}"

	RenewalReason.SIGNATURES_BROKEN ->
		"none of its signatures verifies: the document or the signatures were changed after they were made, " +
			"or their signing certificates are missing, so there is nothing to preserve"

	else ->
		"the deadline for the required preservation step has passed" +
			assessment.dueAt?.let { " (expired $it)" }.orEmpty()
}

/**
 * That a last attempt to obtain revocation data for a document past its final deadline, which its [assessment] gives,
 * confirmed that there is none, and whose signature that concerns.
 */
internal fun confirmedUnrecoverableMessage(assessment: RenewalAssessment): String {
	val holders = assessment.expiredSigners
	val whose = if (holders.isEmpty()) "" else " for the signature of ${shownNames(holders)}"
	return "the attempt confirmed no usable revocation data can be obtained$whose: the deadline passed " +
		"${assessment.dueAt} and the original was left unchanged"
}

/**
 * The start of a sentence that says whose signing certificates expired, as far as the [assessment] names them, and when
 * the first of them did.
 */
private fun expiredCertificates(assessment: RenewalAssessment): String {
	val holders = assessment.expiredSigners.distinct()
	val whose = if (holders.isEmpty()) "" else " of ${shownNames(holders)}"
	return if (holders.size > 1) {
		"the signing certificates$whose expired" + assessment.dueAt?.let { ", the first on $it," }.orEmpty()
	} else {
		"the signing certificate$whose expired" + assessment.dueAt?.let { " on $it" }.orEmpty()
	}
}

/** The [names], each once and as a report shows a name that a certificate gives ([shownInReport]). */
private fun shownNames(names: List<String>): String = names.distinct().joinToString { shownInReport(it) }
