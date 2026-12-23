package cz.pizavo.omnisign.data.repository

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.InterruptedIOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * Keeps a [ProxyLogin] that its proxy has refused from being sent again and again. A company's proxy
 * checks a login against the Windows domain, which locks the account after a few failed logons, and
 * OmniSign makes dozens of requests at a time, such as those for the trusted lists.
 *
 * - After a refusal the login is not sent for [PAUSE], and a warning says so and what to do. It says
 *   so again only for a refusal that follows after the proxy had taken the login. The pause ends by
 *   itself, as a server runs for months and a proxy may refuse a good login once.
 * - A login the proxy has not taken in the last [PROVEN_FOR] is tried by one request at a time, and
 *   the others wait for its outcome. While none comes, one more request may try it each time
 *   [patience] has passed since the last was let through, so that a slow proxy holds nobody for ever
 *   and a wrong password is not sent by every request that was on its way. A request that ends without
 *   one, as when the proxy closes the connection, lets the next try the login at once: a broken
 *   connection says nothing about the login, and a proxy that is down would hold up every request.
 * - A request that was let through asks again before each message that carries the login
 *   ([stillAdmits]), so that it does not send one again, after a broken connection for example, that
 *   was refused meanwhile.
 * - Over `http` a server can answer `407` through a proxy that has taken the login. Where the address
 *   of the request comes from a document, such an answer must not pause the login, or a document could
 *   cut the program off the network. It makes the login doubtful instead, for at most [PAUSE]:
 *   requests of that kind do not get it, and any other may try it, one at a time, as if it had never
 *   been taken. The proxy's answer to one of those ends the doubt or pauses the login.
 *
 * The login is compared as a whole, so another password, username, host or port is another login and
 * is sent at once. All of it is held in memory only, for as long as the program runs, and no message
 * holds the password. Every loader of a program has to share one guard.
 *
 * @property timeSource Measures every time here: the system's monotonic clock, or one a spec sets.
 * @property patience How long after the last request let through the next may try a login whose trial
 *   has no outcome yet.
 */
class ProxyLoginGuard(
	private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
	private val patience: Duration = 5.seconds,
) {
	/**
	 * What is known about one login: when its proxy last refused and last took it, when a server may
	 * have pretended that it was refused, when a request was last let through with it and how many are
	 * on their way, and whether its refusal has been warned about.
	 */
	private inner class Record {
		var refusedAt: ComparableTimeMark? = null
		var acceptedAt: ComparableTimeMark? = null
		var doubtedAt: ComparableTimeMark? = null
		var admittedAt: ComparableTimeMark? = null
		var trials = 0
		var warned = false

		/** Whether the login was refused less than [PAUSE] ago. */
		fun isPaused(): Boolean = refusedAt.isWithin(PAUSE)

		/** Whether an answer that need not be the proxy's refused the login less than [PAUSE] ago. */
		fun isDoubtful(): Boolean = doubtedAt.isWithin(PAUSE)

		/** Why a request does not get the login now, or `null` when it may, for which [mayBeRelayed] counts. */
		fun withheld(mayBeRelayed: Boolean): ProxyLoginAdmission? = when {
			isPaused() -> ProxyLoginAdmission.PAUSED
			mayBeRelayed && isDoubtful() -> ProxyLoginAdmission.DOUBTFUL
			else -> null
		}

		/** Whether a request may not try the login yet, as another's trial is still without an outcome. */
		fun isOnTrial(): Boolean = trials > 0 && !acceptedAt.isWithin(PROVEN_FOR) && admittedAt.isWithin(patience)

		/** Whether this moment exists and lies less than [duration] back. */
		private fun ComparableTimeMark?.isWithin(duration: Duration): Boolean =
			this != null && elapsedNow() < duration
	}

	private val lock = ReentrantLock()
	private val outcome = lock.newCondition()
	private val records = mutableMapOf<ProxyLogin, Record>()

	/**
	 * Whether [login] may be sent now, after waiting for the outcome of another request's trial of it.
	 * A caller that gets [ProxyLoginAdmission.GRANTED] has to report the outcome with [accepted],
	 * [refused], [doubted] or [undecided], once.
	 *
	 * @param mayBeRelayed Whether a `407` to the request may come from a server a document names, and
	 *   not from the proxy.
	 * @param isAborted Whether the request has been cancelled, which ends the wait.
	 * @throws InterruptedIOException When the thread is interrupted, which it stays, or the request has
	 *   been cancelled. The login must not be sent then either.
	 */
	fun admit(
		login: ProxyLogin,
		mayBeRelayed: Boolean = false,
		isAborted: () -> Boolean = { false },
	): ProxyLoginAdmission = lock.withLock {
		val record = records.getOrPut(login) { Record() }
		while (true) {
			if (Thread.currentThread().isInterrupted || isAborted()) {
				throw InterruptedIOException("The request was cancelled before it logged in to the proxy")
			}
			record.withheld(mayBeRelayed)?.let { return it }
			if (!record.isOnTrial()) break
			awaitOutcome()
		}
		record.trials++
		record.admittedAt = timeSource.markNow()
		ProxyLoginAdmission.GRANTED
	}

	/**
	 * Whether a request that [admit] let through may still send [login], or another request's outcome
	 * has withheld it since. It asks before each message that carries the login, and never waits.
	 *
	 * @param mayBeRelayed Whether a `407` to the request may come from a server a document names, and
	 *   not from the proxy.
	 */
	fun stillAdmits(login: ProxyLogin, mayBeRelayed: Boolean = false): ProxyLoginAdmission = lock.withLock {
		records.getOrPut(login) { Record() }.withheld(mayBeRelayed) ?: ProxyLoginAdmission.GRANTED
	}

	/**
	 * Report that the proxy took [login], which ends any doubt about it. A pause that began meanwhile
	 * stays: the login was sent before the refusal, so it says nothing about the account since.
	 */
	fun accepted(login: ProxyLogin) = report(login) { record ->
		if (!record.isPaused()) {
			record.acceptedAt = timeSource.markNow()
			record.doubtedAt = null
			record.warned = false
		}
	}

	/** Report that the proxy refused [login], which pauses it, and warn unless that was done already. */
	fun refused(login: ProxyLogin) = report(login) { record ->
		record.refusedAt = timeSource.markNow()
		if (!record.warned) {
			record.warned = true
			logger.warn {
				"The proxy ${login.hostAndPort()} refused the username and password of '${login.username}'. They " +
						"are not sent again for ${PAUSE.inWholeMinutes} minutes, so that repeated attempts do not " +
						"lock the account, and requests through the proxy fail until then. If the password has " +
						"changed, enter the new one, which is sent at once: in the desktop app in Settings → " +
						"Network → Proxy, for the CLI with 'omnisign config set --proxy-password -' or in the " +
						"proxy environment variable, and on the server in OMNISIGN_PROXY_PASSWORD, with a restart."
			}
		}
	}

	/**
	 * Report that [login] was refused by the proxy or by the server behind it, which nobody can tell
	 * apart. It makes the login doubtful and no longer proven.
	 */
	fun doubted(login: ProxyLogin) = report(login) { record ->
		record.doubtedAt = timeSource.markNow()
		record.acceptedAt = null
	}

	/**
	 * Report that [login] was sent, or was about to be, and that its proxy did not say whether it takes
	 * it, after which the next request may try it.
	 */
	fun undecided(login: ProxyLogin) = report(login) {}

	/** End one trial of [login] with what [update] notes about it, and wake the requests waiting for it. */
	private fun report(login: ProxyLogin, update: (Record) -> Unit) = lock.withLock {
		val record = records.getOrPut(login) { Record() }
		record.trials--
		update(record)
		outcome.signalAll()
	}

	/**
	 * Wait for another request to report an outcome, for [WAIT_STEP] at most, after which the caller
	 * looks again whether it still has to wait. An interrupted thread waits no longer and stays
	 * interrupted.
	 */
	private fun awaitOutcome() {
		try {
			outcome.awaitNanos(WAIT_STEP.inWholeNanoseconds)
		} catch (_: InterruptedException) {
			Thread.currentThread().interrupt()
		}
	}

	companion object {
		/** How long a login is not sent after its proxy refused it. */
		val PAUSE: Duration = 15.minutes

		/** How long after its proxy took it a login is sent by any number of requests at once. */
		val PROVEN_FOR: Duration = 1.minutes

		/** How often a waiting request looks whether it was cancelled or its turn has come. */
		private val WAIT_STEP: Duration = 100.milliseconds
	}
}
