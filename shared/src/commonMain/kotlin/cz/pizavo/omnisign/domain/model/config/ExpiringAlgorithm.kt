package cz.pizavo.omnisign.domain.model.config

import kotlinx.datetime.LocalDate

/**
 * An algorithm that a validation policy accepts only until a date that lay ahead when the policy was issued, as
 * [cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort] reads it from the policy.
 *
 * @property algorithm The algorithm, by the name the policy gives it, such as `RSA`.
 * @property keySize The key size in bits from which the date counts, or `null` for an entry of the policy without
 *   one, such as that of a hash algorithm.
 * @property date The day on which the algorithm expires. It counts as expired for the whole of that day, in UTC.
 * @property latestDate The latest date a setting of the user's own can sensibly give the algorithm, or `null` when
 *   nothing limits it: the date the policy gives the next larger key size of the same algorithm, as a smaller key is
 *   not to be accepted longer than a larger one. An entry without a key size, of an algorithm the policy dates by
 *   key size elsewhere, has its own [date] here, because a date for the bare name only ever moves such an
 *   algorithm's dates earlier ([AlgorithmConstraintsConfig.expirationDateOverrides]).
 */
data class ExpiringAlgorithm(
	val algorithm: String,
	val keySize: Int?,
	val date: LocalDate,
	val latestDate: LocalDate? = null,
) {

	/** The key under which [AlgorithmConstraintsConfig.expirationDateOverrides] holds another date for this entry. */
	val key: AlgorithmDateKey
		get() = AlgorithmDateKey.of(algorithm, keySize)
}
