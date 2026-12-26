package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning

/**
 * Result of [DssWarningSanitizer.sanitize].
 *
 * @property annotatedSummaries Grouped, user-friendly warnings with affected entity IDs preserved.
 * @property raw The original raw warning strings for JSON / verbose output.
 * @property categories The set of [DssWarningSanitizer.WarningCategory] buckets that had at least one
 *   match, including the buckets the caller asked to suppress.
 * @property suppressed The categories the caller asked to hide, as passed to [DssWarningSanitizer.sanitize].
 * @property withoutAuthority The names of the holders of the certificates whose chain holds no authority, since
 *   their own issuer was not found (see [IssuerlessCertificate.isWithoutAuthority]), by the identifiers of the
 *   certificates. No level that takes revocation data can be reached with one.
 */
data class SanitizedWarnings(
	val annotatedSummaries: List<AnnotatedWarning>,
	val raw: List<String>,
	val categories: Set<DssWarningSanitizer.WarningCategory> = emptySet(),
	val suppressed: Set<DssWarningSanitizer.WarningCategory> = emptySet(),
	val withoutAuthority: Map<String, String> = emptyMap(),
) {
	/**
	 * Plain-text English summaries derived from [annotatedSummaries] for backward-compatible
	 * consumers (CLI, JSON, verbose output). Frontends that localize render [annotatedSummaries]
	 * directly instead.
	 */
	val summaries: List<String>
		get() = annotatedSummaries.map { it.summary.english() }
	
	/**
	 * Whether any category reported to the user relates to missing or failed revocation data.
	 *
	 * [suppressed] categories are excluded: a warning the caller deliberately hides must not
	 * trigger the revocation confirmation prompt either, or the prompt would appear with nothing
	 * in the warning list to justify it.
	 */
	val hasRevocationWarnings: Boolean
		get() = categories.any { it.isRevocationRelated && it !in suppressed }

	/**
	 * Whether any category reported to the user means the augmentation could not embed the long-term
	 * validation material the requested level needs (see
	 * [DssWarningSanitizer.WarningCategory.blocksLongTermMaterial]).
	 *
	 * Drives the archiving path: an extension that raises this produced a document below its target
	 * level, or one whose old revocation data it could not refresh, so the desktop asks before saving it
	 * and the scheduler refuses to overwrite the original with it. [suppressed] categories are excluded for
	 * the same reason as in [hasRevocationWarnings].
	 */
	val longTermMaterialMissing: Boolean
		get() = categories.any { it.blocksLongTermMaterial && it !in suppressed }

	/**
	 * Whether the operation embedded revocation data that still does not cover the time it has to —
	 * which, on an augmentation whose whole purpose was to refresh it, means nothing newer could be
	 * obtained (see [DssWarningSanitizer.WarningCategory.FRESH_REVOCATION_MISSING]).
	 *
	 * Deliberately separate from [longTermMaterialMissing]: the output is not deficient, it is
	 * unchanged in the respect the user asked about. The document keeps its level and is worth saving;
	 * what the caller owes the user is the fact that repeating the operation now will achieve just as
	 * little, and the time after which it will not. The warning itself carries that time.
	 */
	val revocationNotRefreshed: Boolean
		get() = DssWarningSanitizer.WarningCategory.FRESH_REVOCATION_MISSING.let {
			it in categories && it !in suppressed
		}
}
