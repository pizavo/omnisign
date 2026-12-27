package cz.pizavo.omnisign.domain.port

import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * Caches per-file archival-renewal verdicts so the scheduler can skip the expensive cryptographic
 * validation of files that are unchanged and not yet due for renewal.
 *
 * The cache only saves work. A document whose entry was lost, or cannot be read, is validated again,
 * and an entry counts only for the file, the profile and the algorithm dates it records and until it
 * falls due, so one that a later verdict should have replaced or removed skips no document that has
 * to be validated.
 *
 * It also keeps which timestamp server came to nothing for a renewal ([doubtedServer]), and by which certificates the
 * timestamps of one that nobody trusts are known ([untrustedServer]), so that the next documents and runs need not pay
 * for a timestamp to learn that again.
 *
 * The JVM implementation persists entries as a small JSON file in the OmniSign config directory.
 * Platforms without filesystem access (e.g. web) may leave this port unregistered.
 */
interface RenewalCheckCache {

	/**
	 * Return the cached entry for [path], or `null` when none exists.
	 */
	fun get(path: String): RenewalCheckCacheEntry?

	/**
	 * Store [entry] for [path], replacing any previous one.
	 *
	 * [get] returns it at once, while it may reach the storage only with [flush].
	 */
	fun put(path: String, entry: RenewalCheckCacheEntry)

	/**
	 * Drop any cached entry for [path], forcing a full check on the next run.
	 *
	 * [get] returns none at once, while the storage may keep the entry until [flush].
	 */
	fun remove(path: String)

	/**
	 * Store the changes made with [put] and [remove] that have not reached the storage yet.
	 *
	 * A renewal run calls it when it ends, however it ends, before it releases the [RenewalLock], as the
	 * next run may read the storage from then on. A failure is logged and never thrown, so that the cache
	 * cannot break a run.
	 */
	fun flush()

	/**
	 * The certificates, DER-encoded and its own first, that the timestamp server at [url] signed with when a renewal
	 * did not keep a document because they could not be checked ([keepDoubtedServer]).
	 *
	 * Empty when nothing is known against the server, and once that is longer ago than [SERVER_DOUBT_LASTS]. The server
	 * may sign with another certificate by then, which only its next timestamp shows.
	 */
	fun doubtedServer(url: String): List<ByteArray>

	/**
	 * Keep [certificates] as those of the timestamp server at [url] that could not be checked just now, or forget the
	 * server when there are none, as a renewal has kept a document with its timestamps.
	 */
	fun keepDoubtedServer(url: String, certificates: List<ByteArray>)

	/**
	 * The certificates, DER-encoded, with which the timestamp server at [url] has made timestamps for extensions while
	 * nobody trusted it, and those of its authorities that came with them ([keepUntrustedServer]).
	 *
	 * Only a timestamp by a server shows its certificate. A document whose newest timestamp is by the configured server
	 * would be renewed in every run if that timestamp were taken for a stranger's, so these are kept for good. They
	 * also tell that the server would be asked in vain for the first timestamp of a signature.
	 */
	fun untrustedServer(url: String): List<ByteArray>

	/**
	 * Keep [certificates] for the timestamp server at [url], beside those kept before, as an extension has just got a
	 * timestamp by it and nobody trusts it.
	 *
	 * [untrustedServer] returns them at once, also when they cannot be stored, so that one run asks for one timestamp
	 * at most to learn them.
	 */
	fun keepUntrustedServer(url: String, certificates: List<ByteArray>)

	companion object {
		/** How long a timestamp server is remembered as one whose certificate could not be checked. */
		val SERVER_DOUBT_LASTS: Duration = 7.days
	}
}
