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
 * Since when all the certificates of one key are revoked, given since when each of them is, or `null` when one of
 * them is good, or when there is none.
 */
internal fun List<Date?>.allRevokedSince(): Date? = if (null in this) null else filterNotNull().maxOrNull()
