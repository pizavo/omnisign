package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * These warnings of a signature or an extension, led by the one that says that it [reached] a level below
 * the [requested] one, or that the level could not be read back when [reached] is `null`.
 *
 * What the signature lacks follows from the level it reached, as each level adds one thing to the one
 * below it: a B-T signature lacks revocation data, a B-B or B-LT one a timestamp. DSS leaves revocation
 * data out for one of three reasons:
 * - It found no issuer for the certificate of a signer or a timestamp server
 *   ([SanitizedWarnings.withoutAuthority]). Signing reports that as [MessageKey.WARNING_ISSUER_NOT_FOUND] and
 *   an extension as an untrusted chain, so the message takes the place of both for these certificates.
 * - It skips a certificate whose chain ends at no trusted one. The message then names that chain and takes the
 *   place of [MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN], together with the certificates that warning names.
 * - It could not get the data, and then the warnings that follow say for which certificates and why.
 *
 * The message's English also comes first in [SanitizedWarnings.raw], as that of every warning OmniSign
 * words itself does.
 */
internal fun SanitizedWarnings.withLevelShortfall(
	reached: SignatureLevel?,
	requested: SignatureLevel,
): SanitizedWarnings {
	val issuerless = withoutAuthority.takeIf { reached == SignatureLevel.PADES_BASELINE_T }.orEmpty()
	val untrustedChain = annotatedSummaries
		.firstOrNull { it.key == MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN }
		?.takeIf { reached == SignatureLevel.PADES_BASELINE_T && issuerless.isEmpty() }
	val shortfall = when {
		reached == null ->
			AnnotatedWarning(LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, requested.name))

		issuerless.isNotEmpty() -> AnnotatedWarning(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_ISSUER_MISSING,
				issuerless.values.distinct().joinToString(),
				reached.name,
				requested.name,
			),
			affectedIds = issuerless.keys.sorted(),
			idNames = issuerless,
		)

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
	val others = (annotatedSummaries - listOfNotNull(untrustedChain).toSet())
		.mapNotNull { it.withoutIssuerless(issuerless.keys) }
	return copy(
		annotatedSummaries = listOf(shortfall) + others,
		raw = listOf(shortfall.summary.english()) + raw,
	)
}

/** The key of the message of this warning, or `null` when it is a literal one. */
private val AnnotatedWarning.key: MessageKey? get() = (summary as? LocalizableText.Keyed)?.key

/**
 * What this warning says of other certificates than [ids], when it is about missing issuers or untrusted chains, or
 * `null` when that is nothing.
 */
private fun AnnotatedWarning.withoutIssuerless(ids: Set<String>): AnnotatedWarning? {
	val rest = affectedIds - ids
	return when {
		key != MessageKey.WARNING_ISSUER_NOT_FOUND && key != MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN -> this
		rest.size == affectedIds.size -> this
		rest.isEmpty() -> null
		else -> AnnotatedWarning(
			summary = DssWarningSanitizer.WarningCategory.REVOCATION_UNTRUSTED_CHAIN.toSummary(rest.toSet(), null),
			affectedIds = rest,
			idNames = idNames - ids,
		)
	}
}
