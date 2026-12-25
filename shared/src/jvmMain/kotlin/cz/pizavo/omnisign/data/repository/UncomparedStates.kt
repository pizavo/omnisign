package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import eu.europa.esig.dss.detailedreport.DetailedReport
import eu.europa.esig.dss.i18n.MessageTag

/**
 * This report, which says of the signatures and document timestamps in [uncompared] that OmniSign could not compare
 * the document with what they cover (see [PageComparison.uncompared]).
 *
 * To DSS they are ones after which the number of pages was changed. That is not known, so what it says of it is taken
 * out, wherever the policy put it. The message takes its place, or is a warning if the policy lets such a change pass.
 *
 * @param details The report in which DSS gives its message about the number of pages.
 */
internal fun ValidationReport.withUncompared(uncompared: Set<String>, details: DetailedReport): ValidationReport {
	val message = LocalizableText.of(MessageKey.VALIDATION_STATE_NOT_COMPARED)

	/** Hand the texts on the signature or timestamp with [id] to [change], with the message in the right place. */
	fun <T> told(
		id: String,
		errors: List<LocalizableText>,
		warnings: List<LocalizableText>,
		infos: List<String>,
		change: (List<LocalizableText>, List<LocalizableText>, List<String>) -> T,
	): T {
		val claim = details.getBasicBuildingBlockById(id)?.fc?.constraint
			?.firstOrNull { it.name.key == MessageTag.BBB_FC_DSFREAP.id }
			?.run { error ?: warning ?: info }?.value?.let { LocalizableText.Literal(it) }
		val (newErrors, newWarnings) = listOf(errors, warnings).map { texts ->
			texts.map { if (it == claim) message else it }
		}
		val missing = listOf(message).filter { it !in newErrors && it !in newWarnings }
		return change(newErrors, newWarnings + missing, infos.filterNot { it == claim?.value })
	}

	/** This timestamp with the message, if it is in [uncompared]. */
	fun TimestampValidationResult.told(): TimestampValidationResult =
		if (timestampId !in uncompared) this else {
			told(timestampId, errors, warnings, infos) { errors, warnings, infos ->
				copy(errors = errors, warnings = warnings, infos = infos)
			}
		}

	return if (uncompared.isEmpty()) this else copy(
		signatures = signatures.map { each ->
			val signature = each.copy(timestamps = each.timestamps.map { it.told() })
			if (each.signatureId !in uncompared) signature else {
				told(each.signatureId, each.errors, each.warnings, each.infos) { errors, warnings, infos ->
					signature.copy(errors = errors, warnings = warnings, infos = infos)
				}
			}
		},
		timestamps = timestamps.map { it.told() },
	)
}
