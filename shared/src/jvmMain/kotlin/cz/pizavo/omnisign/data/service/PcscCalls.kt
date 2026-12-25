package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Calls to the PC/SC stack that are given up once they take longer than [limit], for [PcscMonitorService], which
 * makes the same few calls again and again.
 *
 * A call to a smart-card service, a reader or a card that hangs never returns and cannot be cut short, so each runs on
 * a thread of its own, a daemon that does not keep the process alive, and one that is given up leaves its thread
 * behind. So that a long outage does not pile threads up, a call that hangs is made again only once it has returned
 * after all, or once it has hung for twice as long as the time before: a new one may be answered although the old one
 * never returns.
 *
 * A stack that does not answer is logged once, at WARN. Calls given up while another one hangs, or soon after the last
 * one was given up, are logged at DEBUG, so that a stack that is merely slow does not fill the log either.
 *
 * @property limit How long a call may take.
 */
internal class PcscCalls(private val limit: Duration = DEFAULT_LIMIT) {

	/**
	 * A call that was given up.
	 *
	 * @property task The call, which is done once it has returned after all.
	 * @property pause How long the call is not made anew while [task] hangs.
	 */
	private class GivenUp(val task: FutureTask<*>, val pause: Duration) {

		/** When the call was given up. */
		val since = TimeSource.Monotonic.markNow()

		/** Whether the call has not returned yet. */
		val hangs: Boolean get() = !task.isDone
	}

	private val threads = Executors.newCachedThreadPool { action ->
		thread(start = false, isDaemon = true, name = "omnisign-pcsc-monitor") { action.run() }
	}

	private val givenUp = ConcurrentHashMap<String, GivenUp>()

	/** Whether a call that was given up has not returned yet. */
	val anyHanging: Boolean get() = givenUp.values.any { it.hangs }

	/**
	 * Run [action], the call to the PC/SC stack that [what] describes, and give up on it once it has taken longer than
	 * the limit.
	 *
	 * @param what What the call does, such as `listing the readers`, by which the log names it and by which it is known
	 *   when it is made again.
	 * @param waiting How long the call waits by itself for something to happen, which is allowed on top of the limit.
	 * @return What [action] returned.
	 * @throws PcscNotAnsweringException When the call was given up, or was not made as an earlier one still hangs.
	 * @throws Throwable What [action] threw.
	 */
	fun <T> within(what: String, waiting: Duration = Duration.ZERO, action: () -> T): T {
		val earlier = givenUp[what]
		if (earlier != null && earlier.hangs && earlier.since.elapsedNow() < earlier.pause) {
			throw PcscNotAnsweringException(what)
		}
		val task = FutureTask(action)
		threads.execute(task)
		return try {
			task.get((limit + waiting).inWholeMilliseconds, TimeUnit.MILLISECONDS).also { givenUp.remove(what) }
		} catch (e: ExecutionException) {
			givenUp.remove(what)
			throw e.cause ?: e
		} catch (_: TimeoutException) {
			logGivenUp(what)
			givenUp[what] = GivenUp(task, pause = (earlier?.takeIf { it.hangs }?.pause ?: limit) * 2)
			throw PcscNotAnsweringException(what)
		}
	}

	/**
	 * Log that the call [what] was given up: at WARN, or at DEBUG when another one still hangs or was given up less than
	 * [QUIET_LIMITS] limits ago.
	 */
	private fun logGivenUp(what: String) {
		if (givenUp.values.any { it.hangs || it.since.elapsedNow() < limit * QUIET_LIMITS }) {
			logger.debug { "PC/SC monitor: $what took longer than $limit too" }
		} else {
			logger.warn {
				"PC/SC monitor: $what took longer than $limit, so the smart-card service, a reader or a card does not " +
					"answer; going on without it, and asking again until it does"
			}
		}
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** How long a call to the PC/SC stack may take by default: ten seconds. */
		val DEFAULT_LIMIT: Duration = 10.seconds

		/** For how many times the limit after a call was given up the next one is part of the same outage in the log. */
		private const val QUIET_LIMITS = 6
	}
}
