package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * These warnings of a signing operation, led by the one that says that the signature [reached] a level
 * below the [requested] one, or that its level could not be read back when [reached] is `null`.
 *
 * What the signature lacks follows from the level it reached, as each level adds one thing to the one
 * below it: a B-T signature lacks revocation data, a B-B or B-LT one a timestamp. DSS leaves revocation
 * data out for one of two reasons. It skips a certificate whose chain ends at no trusted one, and then the
 * message names that chain and takes the place of [MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN], which
 * calls the skipped check expected, together with the certificates that warning names. Or it could not get
 * the data, and then the warnings that follow say for which certificates and why.
 *
 * The message's English also comes first in [SanitizedWarnings.raw], as that of every warning OmniSign
 * words itself does.
 */
internal fun SanitizedWarnings.withLevelShortfall(
	reached: SignatureLevel?,
	requested: SignatureLevel,
): SanitizedWarnings {
	val untrustedChain = annotatedSummaries
		.firstOrNull { (it.summary as? LocalizableText.Keyed)?.key == MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN }
		?.takeIf { reached == SignatureLevel.PADES_BASELINE_T }
	val shortfall = when {
		reached == null ->
			AnnotatedWarning(LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, requested.name))

		untrustedChain != null -> untrustedChain.copy(
			summary = LocalizableText.Keyed(
				MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED,
				(untrustedChain.summary as LocalizableText.Keyed).args + listOf(reached.name, requested.name),
			),
		)

		reached == SignatureLevel.PADES_BASELINE_T -> AnnotatedWarning(
			LocalizableText.of(MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING, reached.name, requested.name),
		)

		else -> AnnotatedWarning(
			LocalizableText.of(MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING, reached.name, requested.name),
		)
	}
	return copy(
		annotatedSummaries = listOf(shortfall) + (annotatedSummaries - listOfNotNull(untrustedChain).toSet()),
		raw = listOf(shortfall.summary.english()) + raw,
	)
}
