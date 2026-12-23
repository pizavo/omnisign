package cz.pizavo.omnisign.domain.service

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.algorithmConstraintDate
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker.Companion.DEFAULT_UPDATE_DATE
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock

/**
 * Outcome of an algorithm expiration check for a signing operation.
 */
enum class AlgorithmStatus {
	/** The algorithm is within its validity period. */
	VALID,
	
	/**
	 * The algorithm's expiration date has come but the effective severity is not
	 * [AlgorithmConstraintLevel.FAIL].  Signing may proceed; a warning should be shown.
	 */
	EXPIRED_WARN,
	
	/**
	 * The algorithm's expiration date has come and the effective severity is
	 * [AlgorithmConstraintLevel.FAIL].  Signing must be blocked.
	 */
	EXPIRED_FAIL,
}

/**
 * Evaluates whether a [HashAlgorithm] is acceptable for use in a new signing operation
 * on the given `today` date, according to [AlgorithmConstraintsConfig].
 *
 * Mirrors the DSS `AlgoExpirationDate` evaluation logic exactly:
 *
 * 1. Expiry resolution: [AlgorithmConstraintsConfig.expirationDateOverrides] first, then
 *    [HashAlgorithm.expirationDate].  No expiry date → always [AlgorithmStatus.VALID].
 *    An override whose date [algorithmConstraintDate] cannot read is passed over, as the
 *    validation policy passes it over, so the bundled date applies.
 * 2. If today is before the effective expiry date → [AlgorithmStatus.VALID]. DSS reads the date as
 *    00:00 UTC of its day and holds the algorithm reliable only before that moment, so it is
 *    expired for the whole of its expiration day, and today is the day in UTC.
 * 3. The effective update date is [AlgorithmConstraintsConfig.policyUpdateDate] as
 *    [algorithmConstraintDate] reads it, or the DSS default [DEFAULT_UPDATE_DATE] when it is
 *    null or not a date in that form, which the validation policy leaves out too.
 * 4. If the algorithm's expiry date is **after** the effective update date, the algorithm was
 *    not yet known to be expired when the policy was last updated, so the more lenient
 *    [AlgorithmConstraintsConfig.expirationLevelAfterUpdate] determines the outcome.
 * 5. Otherwise (expired before or on the update date) the algorithm was already known to be
 *    broken when the policy was written, so the stricter
 *    [AlgorithmConstraintsConfig.expirationLevel] determines the outcome.
 *
 * In both cases [AlgorithmConstraintLevel.FAIL] maps to [AlgorithmStatus.EXPIRED_FAIL];
 * any other level maps to [AlgorithmStatus.EXPIRED_WARN]. A level the configuration leaves
 * unset, as [cz.pizavo.omnisign.domain.model.config.ResolvedConfig] leaves one no layer sets,
 * is the one in [AlgorithmConstraintsConfig.DEFAULT], the default ETSI policy's.
 */
class AlgorithmExpirationChecker {
	
	companion object {
		/**
		 * The `UpdateDate` of the default ETSI validation policy bundled with DSS 6.5.1, used when
		 * [AlgorithmConstraintsConfig.policyUpdateDate] is null.
		 *
		 * DSS moves this date when it revises its cryptographic schedule, so it is a snapshot that
		 * `AlgorithmPolicySnapshotTest` compares against the DSS policy on every build.
		 */
		val DEFAULT_UPDATE_DATE: LocalDate = LocalDate(2026, 2, 1)
	}
	
	/**
	 * Return the [AlgorithmStatus] for [algorithm] on [today], a day in UTC as DSS counts its dates,
	 * using [config].
	 *
	 * Consults [AlgorithmConstraintsConfig.expirationDateOverrides] first so that user- or
	 * app-defined dates take precedence over the bundled DSS snapshot in
	 * [HashAlgorithm.expirationDate].
	 */
	@Suppress("ReturnCount")
	fun check(
		algorithm: HashAlgorithm,
		config: AlgorithmConstraintsConfig,
		today: LocalDate = Clock.System.todayIn(TimeZone.UTC),
	): AlgorithmStatus {
		val expiry = effectiveExpirationDate(algorithm, config) ?: return AlgorithmStatus.VALID
		if (today < expiry) return AlgorithmStatus.VALID
		val updateDate = config.policyUpdateDate
			?.let { algorithmConstraintDate(it) }
			?: DEFAULT_UPDATE_DATE
		val level = if (expiry > updateDate)
			config.expirationLevelAfterUpdate ?: AlgorithmConstraintsConfig.DEFAULT.expirationLevelAfterUpdate!!
		else
			config.expirationLevel ?: AlgorithmConstraintsConfig.DEFAULT.expirationLevel!!
		return if (level == AlgorithmConstraintLevel.FAIL) AlgorithmStatus.EXPIRED_FAIL
		else AlgorithmStatus.EXPIRED_WARN
	}
	
	/**
	 * Return the effective expiration date for [algorithm], consulting
	 * [AlgorithmConstraintsConfig.expirationDateOverrides] before the bundled
	 * [HashAlgorithm.expirationDate] snapshot. An override whose date [algorithmConstraintDate]
	 * cannot read counts as no override, as it does in the validation policy. The overrides are read
	 * as the validation policy reads them ([AlgorithmConstraintsConfig.withPolicyAlgorithmNames]), so
	 * an override names [algorithm] by its constant or by its [HashAlgorithm.dssName] alike.
	 */
	fun effectiveExpirationDate(
		algorithm: HashAlgorithm,
		config: AlgorithmConstraintsConfig,
	): LocalDate? = config.withPolicyAlgorithmNames().expirationDateOverrides[algorithm.dssName]
		?.let { algorithmConstraintDate(it) }
		?: algorithm.expirationDate
	
	/**
	 * Return a human-readable expiration warning message for [algorithm], using the
	 * effective expiration date from [config] if an override is present: the English of
	 * [MessageKey.SIGNING_ALGORITHM_EXPIRED], the message of the error that refuses [algorithm] under
	 * a FAIL level.
	 */
	fun warningMessage(algorithm: HashAlgorithm, config: AlgorithmConstraintsConfig): String =
		LocalizableText.of(
			MessageKey.SIGNING_ALGORITHM_EXPIRED,
			algorithm.name,
			effectiveExpirationDate(algorithm, config).toString(),
		).english()
}

