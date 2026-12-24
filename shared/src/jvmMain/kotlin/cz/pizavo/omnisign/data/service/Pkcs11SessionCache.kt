package cz.pizavo.omnisign.data.service

import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import kotlin.time.ComparableTimeMark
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
 * Every session is closed on a thread of its own ([startClosing]), so that a token that hangs leaves no
 * other logged in. Whoever closes one waits for that thread no longer than [closeTimeout], and does so even
 * when it is interrupted ([awaitClosed]). A close that takes longer goes on without anybody waiting for it, and
 * until it ends the token is not [ready for a login][readyForLogin]: the close would log out whoever logs in
 * meanwhile. Only where the JVM can start no thread does the call that dropped the session log the token out
 * itself, with [mutex] held, so that a slow token then holds up every other call, and [close] for longer than
 * [closeTimeout].
 *
 * Closing any connection to a PKCS#11 token logs the token out for every session the process holds
 * with it, so a close that lands while a token is being unlocked, after its login and before its
 * session is stored, ends that login too. The cache therefore counts the logouts it learns of in
 * each token's [generation]: [invalidate], which a signature also calls once it has closed a
 * connection it opened for itself alone, and the countdown of an idle session each count the token as
 * logged out once its session has closed, and [invalidateAll] counts every token already as it takes
 * the sessions out of use. An unlock reads the generation before
 * it logs in and hands it to [put], which closes the session rather than keep it when the token has
 * been logged out since; the next signature then asks for the PIN again. An unlock can also store its
 * session after that close and before the count, while the generation still matches, so the count
 * drops the session it finds as well ([dropSessions]). That may drop one that logged in only after the
 * close, which costs another PIN prompt, where one kept logged out would fail the next signature.
 *
 * A signature, a listing and an unlock use a token with its lock held ([Pkcs11TokenLocks]), and so does the
 * countdown while it closes a session that has gone unused, so none of them logs the token out for another.
 * A removed card and a rescan do not wait for the lock, as whoever holds it may be waiting for that very card,
 * or may never give it back. [invalidateAll] therefore only takes the sessions out of use, and each is closed
 * with the lock of its token held: by a coroutine of its own that waits for the lock, or before that by the next
 * one that takes the lock to log in ([readyForLogin]). Only [close] closes sessions without the lock, so that a
 * signature under way cannot hold up the process as it ends.
 *
 * Thread-safety: the sessions, those taken out of use, their idle countdowns, the generations, the threads that
 * close sessions and whether the cache is closed are guarded by [mutex], and a countdown is only ever stopped with
 * it held, so a countdown that has run out closes its session only while it is still the session's current one. A
 * session leaves the cache and gets its thread in one step under [mutex], so [close], which takes it too,
 * either finds the session or the thread that closes it.
 *
 * @param idleTimeout How long a session may go unused before it is closed.
 * @param scope Where the countdowns that close idle sessions run, and what closes those that [invalidateAll]
 *   takes out of use.
 * @param closeTimeout How long whoever closes sessions waits for their tokens to log out; zero or less, and it
 *   does not wait.
 * @param startThread Starts the thread that runs one logout, and returns it. The thread must not keep the
 *   process alive.
 * @param tokenLocks The lock of each token, which those who use the tokens must share. One is waited for
 *   without [mutex] held, as their holders call this cache.
 */
class Pkcs11SessionCache(
	private val idleTimeout: Duration = DEFAULT_IDLE_TIMEOUT,
	private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
	private val closeTimeout: Duration = DEFAULT_CLOSE_TIMEOUT,
	private val startThread: (() -> Unit) -> Thread = { logout ->
		thread(isDaemon = true, name = "omnisign-pkcs11-logout", block = logout)
	},
	private val tokenLocks: Pkcs11TokenLocks = Pkcs11TokenLocks(),
) : AutoCloseable {

	private val mutex = Mutex()
	private val sessions = mutableMapOf<String, HeldSession>()
	private val logouts = mutableMapOf<String, Long>()

	/** The sessions [invalidateAll] took out of use that nobody has started to close yet. */
	private val retired = mutableListOf<DroppedSession>()

	/** Whether [close] has been called, after which [put] keeps no session. */
	private var closed = false

	/** The closes under way, those that ended since the last one started included. */
	private var closings = emptyList<Closing>()

	/**
	 * The generation of [tokenId]'s login: how many times the cache has learnt that the token was
	 * logged out. An unlock reads it before it logs in to the token and hands it to [put].
	 */
	suspend fun generation(tokenId: String): Long = mutex.withLock { generationOf(tokenId) }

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
	 * An unlock passes the [generation] of [tokenId] it read before it logged in to the token as
	 * [generation]. When the token has been logged out since, the generation no longer matches, and
	 * [session], whose login that logout has ended, is closed rather than stored. Without [generation],
	 * [session] is stored whatever happened to the token meanwhile.
	 *
	 * Once the cache is closed ([close]), as when an unlock ends while the app is quitting, [session] is
	 * closed rather than stored too, as nothing would log its token out any more.
	 *
	 * It completes even when the calling coroutine is cancelled, as a logged-in session that is not
	 * stored would never be closed.
	 */
	suspend fun put(tokenId: String, session: CachedSession, generation: Long? = null) {
		withContext(NonCancellable) {
			val closing = mutex.withLock {
				val loggedOut = generation != null && generation != generationOf(tokenId)
				if (closed || loggedOut) return@withLock startClosing(listOf(DroppedSession(tokenId, session)))
				val held = HeldSession(session)
				restartCountdown(tokenId, held)
				val replaced = sessions.put(tokenId, held)?.also { it.stopCountdown() }?.session
				startClosing(listOfNotNull(replaced?.let { DroppedSession(tokenId, it) }))
			}
			awaitLogout(closing)
		}
	}

	/**
	 * Drop and close the session held for [tokenId], if any, and count the token as logged out
	 * ([generation]), as it is once that session has closed, and as it is too when the caller has
	 * closed a connection of its own to the token. A session stored meanwhile is dropped too
	 * ([dropSessions]).
	 *
	 * It completes even when the calling coroutine is cancelled, which its callers rely on when they
	 * report a connection they have closed.
	 */
	suspend fun invalidate(tokenId: String) = dropSessions(tokenId)

	/**
	 * Take every cached session out of use, so that neither [get] nor [borrow] finds it any more, count every
	 * token as logged out ([generation]), so that an unlock under way does not store its session either, and
	 * return the job that then closes the sessions, each with the lock of its token held. Called on any PC/SC
	 * reader-state change so a removed or swapped card can never leave a stale, unusable session behind, and
	 * when the user rescans for tokens.
	 *
	 * It waits for no token: neither for one to log out, which one that hangs never does, nor for a signature to
	 * finish with one. A search for tokens that waited here would keep every later one waiting too.
	 *
	 * It completes even when the calling coroutine is cancelled.
	 */
	suspend fun invalidateAll(): Job = withContext(NonCancellable) {
		mutex.withLock {
			logouts.keys.toList().forEach(::countLogout)
			retired += takeHeld { true }
			val tokenIds = retired.mapTo(mutableSetOf()) { it.tokenId }
			scope.launch {
				tokenIds.forEach { tokenId -> launch { tokenLocks.withLock(tokenId) { readyForLogin(tokenId) } } }
			}
		}
	}

	/**
	 * Close the sessions of [tokenId] that [invalidateAll] took out of use and nobody has closed yet, and return
	 * whether no connection to the token is still closing, so that a new login lasts.
	 *
	 * Whoever is about to log in to a PKCS#11 token calls it with the token's lock held ([Pkcs11TokenLocks]), and
	 * does not log in when it returns `false`, which it does no later than [closeTimeout] after the close began.
	 */
	suspend fun readyForLogin(tokenId: String): Boolean {
		if (mutex.withLock { retired.any { it.tokenId == tokenId } }) invalidate(tokenId)
		return !isHanging(tokenId)
	}

	/**
	 * Whether a session of [tokenId] has not finished closing [closeTimeout] after that began. While one still
	 * has time left, this waits until it has closed or its time is up.
	 *
	 * A session that waits for a signature to finish with the token is not closing yet, and does not count.
	 */
	suspend fun isHanging(tokenId: String): Boolean =
		mutex.withLock { closings.filter { it.tokenId == tokenId } }.any { closing ->
			val left = closeTimeout - closing.startedAt.elapsedNow()
			runInterruptible(Dispatchers.IO) { !closing.thread.join(left.toJavaDuration()) }
		}

	/**
	 * Count [tokenId] as logged out ([generation]), take the sessions held for it out of the cache and close
	 * those, and repeat until none was held.
	 *
	 * Closing a session logs its token out for every other session with it, so each close is followed by
	 * another count: an unlock that logged in before the close either finds the generation moved on when
	 * it stores its session ([put]), or has stored it already, and that count takes it out.
	 *
	 * It waits for the sessions to close without [mutex] held, as a token may be slow to log out, and no longer
	 * than [closeTimeout] ([awaitLogout]). It completes even when the calling coroutine is cancelled, as a logout
	 * left uncounted would let an unlock keep a session that is no longer logged in.
	 */
	private suspend fun dropSessions(tokenId: String) {
		withContext(NonCancellable) {
			do {
				val closing = mutex.withLock {
					if (tokenId in logouts) countLogout(tokenId)
					startClosing(take { it == tokenId })
				}
				awaitLogout(closing)
			} while (closing.isNotEmpty())
		}
	}

	/**
	 * Close every session, those [invalidateAll] took out of use included, waiting for any countdown that holds
	 * [mutex] meanwhile. The JVM Koin module calls it when Koin stops.
	 *
	 * This waits for the tokens to log out, those another call or an idle countdown is closing already
	 * included, for all of them together no longer than [closeTimeout], and not at all when it is zero or
	 * less: a token that is slow to answer, or was unplugged, could otherwise hold up the process that is
	 * ending. How many are not closed by then is logged, and those are left to end with the process. A token
	 * no thread could be started for ([startClosing]) is logged out before that wait, however long it takes.
	 */
	override fun close() {
		val closing = runBlocking { drain() }
		val left = awaitClosed(closing, closeTimeout)
		if (left > 0) {
			logger.warn {
				"Logging out $left of ${closing.size} PKCS#11 token(s) took longer than $closeTimeout; " +
					"those not logged out yet are left to end with the process"
			}
		}
	}

	/**
	 * Mark the cache closed, so that [put] keeps no session from now on, start closing every held session,
	 * waiting for any countdown that holds [mutex] meanwhile, and return the threads that close these and
	 * the sessions dropped before them.
	 */
	private suspend fun drain(): List<Closing> = mutex.withLock {
		closed = true
		startClosing(take { true })
		closings
	}

	/**
	 * Take the sessions of the tokens whose ids [affected] accepts out of the cache, those held as well as those
	 * out of use already ([retired]), and return them, which the caller closes ([startClosing]) before it releases
	 * [mutex]. Called with [mutex] held.
	 */
	private fun take(affected: (String) -> Boolean): List<DroppedSession> {
		val outOfUse = retired.filter { affected(it.tokenId) }
		retired.removeAll { affected(it.tokenId) }
		return outOfUse + takeHeld(affected)
	}

	/**
	 * Take the sessions held for the tokens whose ids [affected] accepts out of the cache, stop their
	 * countdowns, and return them. Called with [mutex] held.
	 */
	private fun takeHeld(affected: (String) -> Boolean): List<DroppedSession> =
		sessions.keys.filter(affected).mapNotNull { tokenId ->
			sessions.remove(tokenId)?.also { it.stopCountdown() }?.let { DroppedSession(tokenId, it.session) }
		}

	/**
	 * Close the tokens of [dropped], sessions the cache no longer holds or never kept, which logs them out,
	 * each on a thread of its own, and return these closes. The caller waits for them once it has released
	 * [mutex] ([awaitLogout]), and [close] waits for those still running. Called with [mutex] held.
	 *
	 * Where the JVM cannot start a thread, as when the system allows the process no more of them, the token
	 * is closed before this returns, as nothing else would log it out any more. [mutex] stays held for as
	 * long as that takes.
	 */
	private fun startClosing(dropped: List<DroppedSession>): List<Closing> {
		val started = dropped.mapNotNull { (tokenId, session) ->
			try {
				Closing(tokenId, startThread { closeQuietly(session.token) }, TimeSource.Monotonic.markNow())
			} catch (e: Error) {
				logger.warn(e) { "No thread could be started to log out a PKCS#11 token; logging it out without one" }
				closeQuietly(session.token)
				null
			}
		}
		closings = closings.filter { it.thread.isAlive } + started
		return started
	}

	/**
	 * Wait for [closing], closes just begun ([startClosing]), to end, no longer than [closeTimeout], and log the
	 * tokens that take longer, which nobody can log in to until their close ends ([readyForLogin]).
	 */
	private fun awaitLogout(closing: List<Closing>) {
		if (awaitClosed(closing, closeTimeout) == 0) return
		logger.warn {
			"Logging out ${closing.filter { it.thread.isAlive }.map { it.tokenId }} took longer than $closeTimeout; " +
				"OmniSign does not log in to such a PKCS#11 token again until that has ended"
		}
	}

	/**
	 * Wait for the threads of [closing] to end, for all of them together no longer than [timeout], and return
	 * how many are left.
	 *
	 * An interrupt does not cut the wait short, as the logout would then go uncounted and an unlock could
	 * keep a session that is no longer logged in ([dropSessions]). The calling thread is interrupted again
	 * once the wait is over.
	 */
	private fun awaitClosed(closing: List<Closing>, timeout: Duration): Int {
		val deadline = TimeSource.Monotonic.markNow() + timeout
		val pending = ArrayDeque(closing.map { it.thread })
		var left = 0
		var interrupted = false
		while (pending.isNotEmpty()) {
			try {
				if (!pending.first().join((-deadline.elapsedNow()).toJavaDuration())) left++
				pending.removeFirst()
			} catch (_: InterruptedException) {
				interrupted = true
			}
		}
		if (interrupted) Thread.currentThread().interrupt()
		return left
	}

	/**
	 * Stop the idle countdown of [held], the session of [tokenId], and start a new one unless a
	 * signature borrows the session. Called with [mutex] held.
	 *
	 * The countdown closes the session with the token's lock held ([Pkcs11TokenLocks]), and waits for whoever
	 * uses the token by then. One stopped while it waits, as when the session is used again, closes nothing.
	 */
	private fun restartCountdown(tokenId: String, held: HeldSession) {
		held.stopCountdown()
		if (held.borrowers > 0) return
		held.countdown = scope.launch {
			delay(idleTimeout)
			tokenLocks.withLock(tokenId) { closeIdle(tokenId, held) }
		}
	}

	/**
	 * Close [held], the session of [tokenId] whose idle countdown has run out, and count the token as logged
	 * out. Nothing happens when the session is no longer the one kept for the token, or when the calling
	 * countdown has been stopped. Called with the token's lock held ([Pkcs11TokenLocks]).
	 */
	private suspend fun closeIdle(tokenId: String, held: HeldSession) {
		val closing = mutex.withLock {
			currentCoroutineContext().ensureActive()
			if (sessions.remove(tokenId, held)) startClosing(listOf(DroppedSession(tokenId, held.session))) else null
		}
		if (closing != null) {
			logger.debug { "Closing the PKCS#11 session of '$tokenId', unused for $idleTimeout" }
			awaitLogout(closing)
			dropSessions(tokenId)
		}
	}

	/** The [generation] of [tokenId]. Called with [mutex] held. */
	private fun generationOf(tokenId: String): Long = logouts.getOrPut(tokenId) { 0L }

	/** Count [tokenId] as logged out once more, which moves its [generation] on. Called with [mutex] held. */
	private fun countLogout(tokenId: String) {
		logouts[tokenId] = generationOf(tokenId) + 1
	}

	/**
	 * Close [token], logging rather than throwing when it fails, as a failed close leaves nothing
	 * the caller could act on. An exception is logged for debugging only, as closing the token of a card
	 * that was removed ends with one. A JVM [Error] is logged as a warning, with its stack trace, as it
	 * means that something in the app is missing or broken, such as a class its Java runtime lacks.
	 * Thrown, either would leave the other tokens the caller closes logged in, and the logout uncounted
	 * ([generation]).
	 */
	private fun closeQuietly(token: AbstractSignatureTokenConnection) {
		try {
			token.close()
		} catch (e: Exception) {
			logger.debug(e) { "Failed to close a cached PKCS#11 session; ignoring" }
		} catch (e: Error) {
			logger.warn(e) { "A JVM error stopped a cached PKCS#11 session from closing; its token may stay logged in" }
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
	 * A session the cache no longer holds, or never kept, which has yet to be closed.
	 *
	 * @property tokenId The id of its token.
	 * @property session The session.
	 */
	private data class DroppedSession(val tokenId: String, val session: CachedSession)

	/**
	 * A session that is being closed.
	 *
	 * @property tokenId The id of its token.
	 * @property thread The thread that closes it, and ends once it has.
	 * @property startedAt When the close began.
	 */
	private class Closing(val tokenId: String, val thread: Thread, val startedAt: ComparableTimeMark)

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

		/** How long whoever closes sessions waits, by default, for their tokens to log out: five seconds. */
		val DEFAULT_CLOSE_TIMEOUT: Duration = 5.seconds

		private val logger = KotlinLogging.logger {}
	}
}
