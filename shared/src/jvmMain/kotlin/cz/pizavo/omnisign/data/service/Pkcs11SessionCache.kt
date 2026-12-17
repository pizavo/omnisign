package cz.pizavo.omnisign.data.service

import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * Process-wide cache of **unlocked** PKCS#11 signing sessions, keyed by the stable token id
 * (`pkcs11-<tokenSerial>`).
 *
 * A PKCS#11 token that hides its certificates behind the user PIN must be authenticated
 * (`C_Login`) before its keys can be enumerated, and DSS re-runs that login on every
 * `keyStore.load()`.  On middleware that drives its own secure PIN pad, each login is a
 * separate pad prompt.  When the user deliberately **unlocks** such a token, this cache holds
 * the opened [AbstractSignatureTokenConnection] together with the keys enumerated in that one
 * login, so the signatures that follow reuse them instead of re-authenticating.
 *
 * While a session is held, the token stays logged in, and a signature with one of its keys needs
 * no PIN; the PIN itself is not kept, as the unlock wipes it once the keys are read. A session is
 * therefore held only while it is in use: once it has gone unused for [idleTimeout], it is closed,
 * which logs the token out, and the next signature asks for the PIN again. Every [get] counts as a
 * use, and a session a signature has borrowed ([borrow]) is not closed for idleness before the
 * signature hands it back ([release]), from when its idle time counts.
 *
 * A session is also closed when the card is removed or the reader is unplugged (the
 * [Pkcs11CacheInvalidator] calls [invalidateAll] on PC/SC reader-state changes), when the user
 * rescans for tokens ([Pkcs11CacheInvalidator.rescan] calls [invalidateAll] too), when it fails
 * to sign (the signature drops it with [invalidate], as its token is most likely gone), when a
 * connection that a signature opened to the same token closes (the signature drops it with
 * [invalidate] too, as that close has logged the token out), when a fresh unlock of the same
 * token replaces it ([put]), and when the cache is closed ([close]). The JVM Koin module closes
 * the cache when Koin stops, which the CLI does as a command ends, however it ends, the server as
 * it stops, through Koin's Ktor plugin, and the desktop app once its window has closed and when a
 * headless renewal ends. Closing it waits for the tokens to log out no longer than [closeTimeout],
 * so that a token that is slow to answer, or was unplugged, cannot hold the process up as it ends.
 *
 * Thread-safety: the sessions and their idle countdowns are guarded by [mutex], and a countdown is
 * only ever stopped with it held, so a countdown that has run out closes its session only while it
 * is still the session's current one. [close] drains the sessions under [mutex] too, as a countdown
 * may run out meanwhile.
 *
 * @param idleTimeout How long a session may go unused before it is closed.
 * @param scope Where the countdowns that close idle sessions run.
 * @param closeTimeout How long [close] waits for the tokens of the sessions it closes to log out; zero
 *   or less, and it does not wait.
 */
class Pkcs11SessionCache(
	private val idleTimeout: Duration = DEFAULT_IDLE_TIMEOUT,
	private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
	private val closeTimeout: Duration = DEFAULT_CLOSE_TIMEOUT,
) : AutoCloseable {

	private val mutex = Mutex()
	private val sessions = mutableMapOf<String, HeldSession>()

	/**
	 * Return the unlocked session held for [tokenId], or null when the token is not unlocked. A
	 * session found counts as used now.
	 */
	suspend fun get(tokenId: String): CachedSession? = mutex.withLock {
		sessions[tokenId]?.also { restartCountdown(tokenId, it) }?.session
	}

	/**
	 * Lend the unlocked session held for [tokenId] to one signature, or return null when the token
	 * is not unlocked.
	 *
	 * The session is not closed for idleness until the signature hands it back with [release], which
	 * it must do once it no longer uses the session, whether it signed or not.
	 */
	suspend fun borrow(tokenId: String): CachedSession? = mutex.withLock {
		sessions[tokenId]?.also {
			it.borrowers++
			restartCountdown(tokenId, it)
		}?.session
	}

	/**
	 * Hand back the session of [tokenId] that [borrow] lent, whose connection is [token]; its idle
	 * time counts from now once no signature still borrows it. Nothing happens when that session was
	 * closed or replaced meanwhile.
	 *
	 * It completes even when the calling coroutine is cancelled, as a session never handed back would
	 * never be closed for idleness.
	 */
	suspend fun release(tokenId: String, token: AbstractSignatureTokenConnection) {
		withContext(NonCancellable) {
			mutex.withLock {
				val held = sessions[tokenId]?.takeIf { it.session.token === token && it.borrowers > 0 }
				if (held != null) {
					held.borrowers--
					restartCountdown(tokenId, held)
				}
			}
		}
	}

	/**
	 * Store [session] under [tokenId], closing and replacing any session previously held for
	 * that id (a fresh unlock supersedes a stale one).
	 *
	 * It completes even when the calling coroutine is cancelled, as a logged-in session that is not
	 * stored would never be closed.
	 */
	suspend fun put(tokenId: String, session: CachedSession) {
		val replaced = withContext(NonCancellable) {
			mutex.withLock {
				val held = HeldSession(session)
				restartCountdown(tokenId, held)
				sessions.put(tokenId, held)?.also { it.stopCountdown() }
			}
		}
		replaced?.let { closeQuietly(it.session.token) }
	}

	/**
	 * Drop and close the session held for [tokenId], if any. No-op when nothing is cached.
	 */
	suspend fun invalidate(tokenId: String) {
		mutex.withLock { sessions.remove(tokenId)?.also { it.stopCountdown() } }
			?.let { closeQuietly(it.session.token) }
	}

	/**
	 * Drop and close every cached session. Called on any PC/SC reader-state change so a removed
	 * or swapped card can never leave a stale, unusable session behind.
	 */
	suspend fun invalidateAll() {
		drain().forEach { closeQuietly(it.session.token) }
	}

	/**
	 * Close every held session, as [invalidateAll] does, waiting for any countdown that holds [mutex]
	 * meanwhile. The JVM Koin module calls it when Koin stops.
	 *
	 * Each session's token is closed, which logs it out, on a thread of its own, so that one that hangs
	 * leaves no other logged in. This waits for all of them together no longer than [closeTimeout], and
	 * not at all when it is zero or less: a token that is slow to answer, or was unplugged, could
	 * otherwise hold up the process that is ending. How many are not closed by then is logged, and
	 * those are left to end with the process.
	 */
	override fun close() {
		val drained = runBlocking { drain() }
		val deadline = TimeSource.Monotonic.markNow() + closeTimeout
		val closing = drained.map { held ->
			thread(isDaemon = true, name = "omnisign-pkcs11-logout") { closeQuietly(held.session.token) }
		}
		val left = closing.count { !it.join((-deadline.elapsedNow()).toJavaDuration()) }
		if (left > 0) {
			logger.warn {
				"Logging out $left of ${drained.size} PKCS#11 token(s) took longer than $closeTimeout; " +
					"those not logged out yet are left to end with the process"
			}
		}
	}

	/**
	 * Take every held session out of the cache and stop its countdown, waiting for any countdown that
	 * holds [mutex] meanwhile, and return the sessions taken, which the caller closes.
	 */
	private suspend fun drain(): List<HeldSession> = mutex.withLock {
		val copy = sessions.values.toList()
		sessions.clear()
		copy.onEach { it.stopCountdown() }
	}

	/**
	 * Stop the idle countdown of [held], the session of [tokenId], and start a new one unless a
	 * signature borrows the session. Called with [mutex] held.
	 */
	private fun restartCountdown(tokenId: String, held: HeldSession) {
		held.stopCountdown()
		if (held.borrowers > 0) return
		held.countdown = scope.launch {
			delay(idleTimeout)
			val idle = mutex.withLock {
				ensureActive()
				sessions.remove(tokenId, held)
			}
			if (idle) {
				logger.debug { "Closing the PKCS#11 session of '$tokenId', unused for $idleTimeout" }
				closeQuietly(held.session.token)
			}
		}
	}

	/**
	 * Close [token], logging rather than throwing when it fails, as a failed close leaves nothing
	 * the caller could act on.
	 */
	private fun closeQuietly(token: AbstractSignatureTokenConnection) {
		try {
			token.close()
		} catch (e: Exception) {
			logger.debug(e) { "Failed to close a cached PKCS#11 session; ignoring" }
		}
	}

	/**
	 * An unlocked token: the open connection and the private-key entries enumerated during its
	 * single login. The keys are reused directly (never re-read via `token.keys`, which would
	 * re-authenticate).
	 *
	 * @property token The opened, authenticated token connection.
	 * @property keys The private-key entries enumerated once when the token was unlocked.
	 */
	data class CachedSession(
		val token: AbstractSignatureTokenConnection,
		val keys: List<DSSPrivateKeyEntry>,
	)

	/**
	 * A [session] the cache holds, with how many signatures borrow it and the countdown that closes
	 * it once it has gone unused.
	 *
	 * @property session The unlocked session.
	 */
	private class HeldSession(val session: CachedSession) {
		/** How many signatures have borrowed the session and not handed it back yet. */
		var borrowers = 0

		/** The countdown that closes the session once it has gone unused, or null while none runs. */
		var countdown: Job? = null

		/** Stop the [countdown], if one runs. */
		fun stopCountdown() {
			countdown?.cancel()
			countdown = null
		}
	}

	/** The default [idleTimeout] and [closeTimeout], and the cache's logger. */
	companion object {
		/** How long a session may go unused, by default, before it is closed: five minutes. */
		val DEFAULT_IDLE_TIMEOUT: Duration = 5.minutes

		/** How long [close] waits, by default, for the tokens it closes to log out: five seconds. */
		val DEFAULT_CLOSE_TIMEOUT: Duration = 5.seconds

		private val logger = KotlinLogging.logger {}
	}
}
