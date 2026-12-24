package cz.pizavo.omnisign.domain.port

import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry

/**
 * Caches per-file archival-renewal verdicts so the scheduler can skip the expensive cryptographic
 * validation of files that are unchanged and not yet due for renewal.
 *
 * The cache only saves work. A document whose entry was lost, or cannot be read, is validated again,
 * and an entry counts only for the file, the profile and the algorithm dates it records and until it
 * falls due, so one that a later verdict should have replaced or removed skips no document that has
 * to be validated.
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
}
