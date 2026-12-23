package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.result.RenewalRunError

/**
 * This error of a renewal run in one line, as `schedule status` lists it: the job, the file when the
 * error is about one, and the reason. An error recorded by a version that did not keep the job has none
 * to name.
 */
fun RenewalRunError.statusText(): String =
	listOfNotNull(job?.let { "job '$it'" }, path.ifEmpty { null }, message).joinToString(": ")
