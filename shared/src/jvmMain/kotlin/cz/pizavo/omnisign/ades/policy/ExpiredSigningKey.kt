package cz.pizavo.omnisign.ades.policy

import kotlinx.datetime.LocalDate

/**
 * What [SigningKeyExpirationChecker] finds about a signing key whose type and size are past their
 * expiration date, under a level that says something about it.
 *
 * @property date The expiration date, from whose first moment in UTC on the key counts as expired.
 * @property refused Whether the level is FAIL, under which the key must not sign. Under the other level,
 *   WARN, it signs and the result says that it has expired.
 */
data class ExpiredSigningKey(
	val date: LocalDate,
	val refused: Boolean,
)
