package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AlgorithmDateKey
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.algorithmConstraintDate
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock

/** The most dates later than the policy's own that are offered for one algorithm. */
private const val MAX_LATER_DATES = 10

/**
 * What the settings dialog shows for one algorithm the validation policy lets expire: the date that applies to it and
 * the dates the user can choose from, as [dateRow] works them out.
 *
 * @property algorithm The algorithm, with the date the policy gives it.
 * @property date The day on which it expires: the policy's, or another one from the settings.
 * @property options The dates to choose from: the policy's own first, then the later ones in their order.
 * @property hasOwnDate Whether the settings hold a date for this very entry. That is so for one that equals the
 *   policy's too: it keeps the algorithm where it is once another policy moves the date.
 * @property setByOtherDate Whether [date] comes from a date the settings give another entry for the same algorithm, so
 *   that one chosen for this entry would change nothing.
 */
data class AlgorithmDateRow(
	val algorithm: ExpiringAlgorithm,
	val date: LocalDate,
	val options: List<LocalDate>,
	val hasOwnDate: Boolean,
	val setByOtherDate: Boolean,
) {

	/**
	 * Whether choosing [chosen] has the algorithm accepted for longer than now, which the user is asked about. The
	 * policy's own date is never asked about, also where it is later than the one that applies.
	 */
	fun acceptsLonger(chosen: LocalDate): Boolean = chosen > date && chosen != algorithm.date
}

/**
 * The row for [algorithm] under these settings, as of [today].
 *
 * The dates offered later than the policy's own are 1 January of each following year, those still ahead, ten at most
 * and none later than [ExpiringAlgorithm.latestDate]. A date the settings hold that is not among them is offered too.
 *
 * As `AdESPolicy` describes, a key is accepted until the latest date among the entries for its size and for smaller
 * ones, and a date for the bare name of an algorithm caps the dates of all its sizes. A date for a smaller size that is
 * later than the policy's for this one, and a cap that is earlier, therefore count whatever is chosen here. No date
 * later than a cap is offered.
 *
 * @param today The current day in UTC, in which the dates count.
 */
fun AlgorithmConstraintsConfig.dateRow(
	algorithm: ExpiringAlgorithm,
	today: LocalDate = Clock.System.todayIn(TimeZone.UTC),
): AlgorithmDateRow {
	val ownDates = ownDatesByKey()
	val key = algorithm.key
	val cap = ownDates[AlgorithmDateKey.of(key.algorithm, keySize = null)].takeIf { key.keySize != null }
	val ofSmallerSize = ownDates.filterKeys { it.isSmallerSizeOf(key) }.values.maxOrNull()
	val own = ownDates[key] ?: algorithm.date
	val chosen = if (key.keySize == null) minOf(own, algorithm.latestDate ?: own) else own
	val date = listOfNotNull(maxOf(chosen, ofSmallerSize ?: chosen), cap).min()
	val latest = listOfNotNull(algorithm.latestDate, cap).minOrNull()
	val firstYear = maxOf(algorithm.date.year, today.year) + 1
	val later = List(MAX_LATER_DATES) { LocalDate(firstYear + it, 1, 1) }.filter { latest == null || it <= latest }
	return AlgorithmDateRow(
		algorithm = algorithm,
		date = date,
		options = listOf(algorithm.date) + (later + date - algorithm.date).distinct().sorted(),
		hasOwnDate = key in ownDates,
		setByOtherDate = (cap != null && cap < algorithm.date) ||
			(ofSmallerSize != null && ofSmallerSize > algorithm.date),
	)
}

/** The dates of these settings by the entry each one is for, without those the validation policy passes over. */
private fun AlgorithmConstraintsConfig.ownDatesByKey(): Map<AlgorithmDateKey, LocalDate> = buildMap {
	expirationDateOverrides.forEach { (text, day) ->
		val key = AlgorithmDateKey.parse(text)
		val date = algorithmConstraintDate(day)
		if (key != null && date != null) put(key, date)
	}
}

/** Whether this key names a smaller size of the algorithm of [other]. */
private fun AlgorithmDateKey.isSmallerSizeOf(other: AlgorithmDateKey): Boolean {
	val size = keySize
	val otherSize = other.keySize
	return algorithm == other.algorithm && size != null && otherSize != null && size < otherSize
}
