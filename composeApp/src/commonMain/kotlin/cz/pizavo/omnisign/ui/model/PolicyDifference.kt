package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.algorithmConstraintDate
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock

/**
 * One way in which stored settings judge expired algorithms differently than the validation policy does, as
 * [differencesFromPolicy] finds it for the settings dialog to name.
 *
 * A validation policy gives algorithms a date on which they expire, and judges one that had expired by the day the
 * policy was issued, such as MD5 and SHA-1, by another level than one that has expired since.
 */
sealed interface PolicyDifference {

	/**
	 * An algorithm that expires on a date the settings name, whatever date the policy gives it.
	 *
	 * @property algorithm The algorithm, by the name the validation policy uses.
	 * @property keySize The key size in bits from which the date counts, or `null` when the settings name none.
	 * @property date The day on which the algorithm expires. It counts as expired for the whole of that day.
	 * @property passed Whether the algorithm has expired by now.
	 */
	data class OwnDate(
		val algorithm: String,
		val keySize: Int?,
		val date: LocalDate,
		val passed: Boolean,
	) : PolicyDifference {

		/**
		 * Whether [date] can only have the algorithm expire earlier than the policy does. The policy dates such an
		 * algorithm by key size, and a date without a size leaves every size that expires sooner as it is.
		 */
		val onlyShortens: Boolean
			get() = keySize == null && algorithm in DATED_BY_KEY_SIZE
	}

	/** What a stored level does with the algorithms that have expired, whichever they are. */
	enum class ExpiredAlgorithms : PolicyDifference {

		/** Every expired algorithm is accepted. */
		ALL_ACCEPTED,

		/** Every algorithm is rejected once it has expired. */
		ALL_REJECTED,

		/** Those that had expired when the policy was issued are accepted. */
		EXPIRED_BEFORE_POLICY_ACCEPTED,

		/** Those that had expired when the policy was issued are rejected. */
		EXPIRED_BEFORE_POLICY_REJECTED,

		/** Those that have expired since the policy was issued are rejected. */
		EXPIRED_SINCE_POLICY_REJECTED,

		/** Those that have expired since the policy was issued give a warning. */
		EXPIRED_SINCE_POLICY_WARNED,

		/** Those that have expired since the policy was issued are accepted without a warning. */
		EXPIRED_SINCE_POLICY_NOT_WARNED,
	}

	companion object {

		/** The algorithms a validation policy dates by key size, by every name DSS reads them under. */
		private val DATED_BY_KEY_SIZE = setOf(
			"RSA", "RSASSA-PSS", "RSASSA_PSS", "DSA", "ECDSA", "EC", "ECC", "PLAIN-ECDSA", "PLAIN_ECDSA",
		)
	}
}

/**
 * What these stored settings change about the validation policy of the given [policyType], as of [today]: first a
 * [PolicyDifference.OwnDate] for each algorithm they date, then what their levels do with the algorithms that have
 * expired. Empty when they change nothing.
 *
 * A level equal to that of the default policy changes nothing about it. Which levels a custom policy file sets is not
 * known here, so every stored level counts as a change of it. A date or a key size the validation policy passes over,
 * because it cannot be read, changes nothing either.
 *
 * @param today The current day in UTC, in which the dates count.
 */
fun AlgorithmConstraintsConfig.differencesFromPolicy(
	policyType: ValidationPolicyType,
	today: LocalDate = Clock.System.todayIn(TimeZone.UTC),
): List<PolicyDifference> = ownDates(today) + levelDifferences(policyType)

/** The dates these settings give single algorithms, as of [today], without those the validation policy passes over. */
private fun AlgorithmConstraintsConfig.ownDates(today: LocalDate): List<PolicyDifference> =
	withPolicyAlgorithmNames().expirationDateOverrides.mapNotNull { (key, text) ->
		val date = algorithmConstraintDate(text)
		val keySize = key.substringAfter(':', missingDelimiterValue = "").toIntOrNull()?.takeIf { it > 0 }
		if (date == null || (':' in key && keySize == null)) {
			null
		} else {
			PolicyDifference.OwnDate(key.substringBefore(':'), keySize, date, passed = date <= today)
		}
	}

/** What the levels these settings store change about the validation policy of the given [policyType]. */
private fun AlgorithmConstraintsConfig.levelDifferences(policyType: ValidationPolicyType): List<PolicyDifference> {
	val policy = when (policyType) {
		ValidationPolicyType.DEFAULT_ETSI -> AlgorithmConstraintsConfig.DEFAULT
		ValidationPolicyType.CUSTOM_FILE -> AlgorithmConstraintsConfig()
	}
	val before = expirationLevel ?: policy.expirationLevel
	val since = expirationLevelAfterUpdate ?: policy.expirationLevelAfterUpdate
	val storedBefore = before.takeIf { it != policy.expirationLevel }
	val storedSince = since.takeIf { it != policy.expirationLevelAfterUpdate }
	val fail = AlgorithmConstraintLevel.FAIL
	return when {
		storedBefore == null && storedSince == null -> emptyList()
		before == fail && since == fail -> listOf(PolicyDifference.ExpiredAlgorithms.ALL_REJECTED)
		storedBefore != null && before != fail && since != null && since != fail ->
			listOf(PolicyDifference.ExpiredAlgorithms.ALL_ACCEPTED)
		else -> listOfNotNull(
			storedBefore?.let {
				if (it == fail) {
					PolicyDifference.ExpiredAlgorithms.EXPIRED_BEFORE_POLICY_REJECTED
				} else {
					PolicyDifference.ExpiredAlgorithms.EXPIRED_BEFORE_POLICY_ACCEPTED
				}
			},
			when (storedSince) {
				null -> null
				AlgorithmConstraintLevel.FAIL -> PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_REJECTED
				AlgorithmConstraintLevel.WARN -> PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_WARNED
				AlgorithmConstraintLevel.INFORM, AlgorithmConstraintLevel.IGNORE ->
					PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_NOT_WARNED
			},
		)
	}
}
