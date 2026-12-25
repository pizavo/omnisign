package cz.pizavo.omnisign.data.repository

import java.util.Date

/**
 * What a revocation list or an OCSP answer says of one certificate.
 *
 * @property made When the list or the answer was made, as it says itself.
 * @property revoked Since when the certificate is revoked, or `null` when it is good.
 * @property isOnHold Whether the certificate is only suspended.
 */
internal class RevocationStatement(val made: Date, val revoked: Date?, val isOnHold: Boolean)

/**
 * Since when the certificate all these statements are about is revoked, or `null` when none says that it is. A
 * suspension does not count once a newer statement says that the certificate is good again.
 */
internal fun List<RevocationStatement>.revokedSince(): Date? = filterNot { statement ->
	statement.isOnHold && any { it.revoked == null && it.made.after(statement.made) }
}.mapNotNull { it.revoked }.minOrNull()

/**
 * Since when a certificate has no say at the time [now], because it was [revoked] or because it is only valid until
 * [notAfter], or `null` when it still has one.
 */
internal fun endOfSay(revoked: Date?, notAfter: Date, now: Date): Date? =
	listOfNotNull(revoked, notAfter.takeIf { it.before(now) }).minOrNull()

/**
 * Since when the certificates of one key have no say any more, given since when each of them has none (see
 * [endOfSay]), or `null` when one of them still has one, or when there is none.
 */
internal fun List<Date?>.endOfAll(): Date? = if (null in this) null else filterNotNull().maxOrNull()
