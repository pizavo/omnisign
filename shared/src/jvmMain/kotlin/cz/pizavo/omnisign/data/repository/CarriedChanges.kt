package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.CarriedPart
import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport

/**
 * This report with a warning for each signature and timestamp after which the attachments or the scripts of the
 * document were changed (see [PageComparison.carriedChanges], from which the [changes] are).
 */
internal fun ValidationReport.withCarriedChanges(changes: Map<String, Set<CarriedPart>>): ValidationReport {
	/** The warnings about what changed after the signature or timestamp with [id]. */
	fun warningsOn(id: String) = changes[id].orEmpty().sorted().map { LocalizableText.of(it.message) }

	/** This timestamp with its warnings. */
	fun TimestampValidationResult.told() = copy(warnings = warnings + warningsOn(timestampId))

	return if (changes.isEmpty()) this else copy(
		signatures = signatures.map { signature ->
			signature.copy(
				warnings = signature.warnings + warningsOn(signature.signatureId),
				timestamps = signature.timestamps.map { it.told() },
			)
		},
		timestamps = timestamps.map { it.told() },
	)
}
