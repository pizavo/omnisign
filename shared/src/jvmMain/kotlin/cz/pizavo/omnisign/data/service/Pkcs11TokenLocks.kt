package cz.pizavo.omnisign.data.service

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One lock per PKCS#11 token, held by whoever has a connection to the token open.
 *
 * A PKCS#11 login counts for the whole process: closing any connection to a token logs it out for every
 * other connection this process has open to it, and their keys then no longer sign. A signature therefore
 * could not finish while a listing, an unlock or another signature that uses the same token closed its
 * connection. The lock is held
 *
 * - by whoever opens a connection of its own, from before the login until the connection has closed;
 * - by a signature that borrows an unlocked session of the [Pkcs11SessionCache], from before it borrows the
 *   session until it has signed and handed it back;
 * - by an unlock that finds or opens such a session, until the cache holds it;
 * - by the cache while it closes a session that has gone unused, or that a rescan or a removed card took out
 *   of use.
 *
 * The cache waits for a session to close for a few seconds only, and then gives the lock back while the close
 * goes on. Whoever is about to log in therefore asks it first, with the lock held, whether the token is
 * [ready][Pkcs11SessionCache.readyForLogin].
 *
 * It is not held while OmniSign asks the user for a PIN, nor once the key has signed, so neither an open
 * dialog nor a slow timestamp server holds up others. A login on the token's own PIN pad is one with the
 * opening of the connection, so others do wait for the user there.
 *
 * The locks are not reentrant, and no one holds those of two tokens at once. Whoever submits a stored PIN
 * takes the lock for that PIN first and the token's lock second, never the other way round. The cache's own
 * lock comes last: it is never held while the lock of a token is waited for.
 *
 * Only what one instance hands out excludes each other, so the JVM Koin module keeps a single one, which the
 * token service, the signing repository and the session cache share.
 */
class Pkcs11TokenLocks {

	private val locks = ConcurrentHashMap<String, Mutex>()

	/**
	 * Wait until nobody else holds the lock of the token [tokenId], and take it. The caller gives it back
	 * with [Lease.release], however its work ends.
	 *
	 * A caller cancelled while it waits ends cancelled, and holds nothing.
	 */
	suspend fun acquire(tokenId: String): Lease {
		val lock = locks.computeIfAbsent(tokenId) { Mutex() }
		val lease = Lease(lock)
		lock.lock()
		return lease
	}

	/**
	 * Run [action] with the lock of the token [tokenId] held, waiting for it as [acquire] does, and give it
	 * back when [action] ends, also when that is with an exception, an [Error] or a cancellation.
	 */
	suspend fun <T> withLock(tokenId: String, action: suspend () -> T): T {
		val lease = acquire(tokenId)
		try {
			return action()
		} finally {
			lease.release()
		}
	}

	/**
	 * The lock of one token, held by the caller [acquire] returned this to.
	 */
	class Lease internal constructor(private val lock: Mutex) {

		private val held = AtomicBoolean(true)

		/**
		 * Give the lock back. Only the first call does: a later one must not take it from whoever holds it
		 * by then.
		 */
		fun release() {
			if (held.compareAndSet(true, false)) lock.unlock()
		}
	}
}
