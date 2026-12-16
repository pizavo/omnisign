package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlin.coroutines.cancellation.CancellationException

/**
 * Concurrency gate that allows at most one execution of a suspending block at a time,
 * with at most one additional execution queued behind it.
 *
 * When multiple callers invoke [runOrCoalesce] concurrently:
 * - The first caller becomes the **leader** and executes the block immediately.
 * - Subsequent callers **coalesce** into a single pending slot and suspend until a
 *   fresh result is available.  Each of them leaves its own block in the slot, in place of
 *   the block of the caller that coalesced before it.
 * - When the leader's block completes and a pending request exists, the leader's
 *   result is **discarded** (it may be stale — e.g., hardware state changed since the
 *   pending request was filed).  The leader then runs the block the slot holds, that of
 *   the caller that coalesced last, so the re-run works on the newest request's inputs
 *   rather than on those the leader started with, and returns its fresh result to itself
 *   and all coalesced waiters.
 * - This loop repeats until a block execution completes with no pending request,
 *   guaranteeing that every caller receives the result of the latest quiescent run.
 *
 * **Cancellation**: if the leader's coroutine is canceled, all coalesced waiters are
 * completed with a [LeaderCancelledException] wrapper (not a raw
 * [kotlinx.coroutines.CancellationException], so the waiters' own coroutines are not
 * cancelled) and the gate returns to the idle state so the next caller can become a new
 * leader.
 *
 * Thread-safety is provided by a single [synchronized] monitor ([lock]) that protects
 * the [running] flag and the pending slot ([pendingDeferred] and [pendingBlock]).  The actual
 * block executes **outside** the monitor, so long-running work does not hold any lock.
 *
 * @param T The result type produced by the gated block.
 */
class ConflatedProbeGate<T> {

	/**
	 * Monitor protecting [running], [pendingDeferred] and [pendingBlock].
	 */
	private val lock = Any()

	/**
	 * Whether a leader is currently executing the block.
	 */
	private var running = false

	/**
	 * The single coalesced slot for callers that arrive while the leader is executing.
	 *
	 * All coalesced callers share the same [CompletableDeferred].  When the leader
	 * finishes a run, it atomically drains this slot and — if non-null — runs
	 * [pendingBlock] so the coalesced callers receive a fresh result.
	 */
	private var pendingDeferred: CompletableDeferred<T>? = null

	/**
	 * The block of the caller that coalesced into [pendingDeferred] last, which the leader runs
	 * next in place of the block it ran before.
	 *
	 * Each coalescing caller replaces it, so that the re-run works on the inputs of the latest
	 * request, such as the configuration a later discovery was asked with, rather than on those
	 * of the leader or of an earlier waiter.  It is set whenever [pendingDeferred] is, and drained
	 * with it.
	 */
	private var pendingBlock: (suspend () -> T)? = null

	/**
	 * Execute [block] with conflated concurrency guarantees.
	 *
	 * At most one [block] runs at a time.  If a block is already running, this
	 * call coalesces into the single pending slot and suspends until the freshest
	 * result is available, and [block] is the one the leader runs next, unless a later
	 * caller coalesces before that run starts and leaves its own block in its place.
	 *
	 * @param block The suspending operation to execute (e.g., PKCS#11 discovery).
	 * @return The result of the latest quiescent run, which ran the block of the latest caller.
	 */
	suspend fun runOrCoalesce(block: suspend () -> T): T {
		val deferred = synchronized(lock) {
			if (!running) {
				running = true
				logger.debug { "No probe running — becoming leader" }
				null
			} else {
				pendingBlock = block
				val existing = pendingDeferred
				if (existing != null) {
					logger.debug { "Probe running with pending request — coalescing into existing waiter" }
					existing
				} else {
					val d = CompletableDeferred<T>()
					pendingDeferred = d
					logger.debug { "Probe running — creating pending request and suspending" }
					d
				}
			}
		}

		return if (deferred == null) {
			executeAsLeader(block)
		} else {
			deferred.await()
		}
	}

	/**
	 * Run [block], and then the blocks of later requests, in a loop until no new pending
	 * request arrives during execution.
	 *
	 * After each run, the pending slot is drained atomically.  If non-null, the result
	 * is discarded and the block of the caller that coalesced last ([pendingBlock]) runs
	 * next.  Accumulated waiters are completed only when the system reaches quiescence (no
	 * pending after a run).
	 *
	 * The [running] flag is set to `false` **inside** the same [synchronized] block that
	 * checks the pending slot, eliminating the race between a leader finishing and a new
	 * caller arriving.
	 *
	 * @param block The leader's own block, which the first run executes.
	 */
	private suspend fun executeAsLeader(block: suspend () -> T): T {
		val accumulatedWaiters = mutableListOf<CompletableDeferred<T>>()
		var nextBlock = block
		var iteration = 0

		try {
			while (true) {
				iteration++
				logger.debug { "Leader executing probe (iteration $iteration)" }

				val result = nextBlock()

				val waiter = synchronized(lock) {
					val w = pendingDeferred
					nextBlock = pendingBlock ?: nextBlock
					pendingDeferred = null
					pendingBlock = null
					if (w == null) {
						running = false
					}
					w
				}

				if (waiter == null) {
					logger.debug {
						"Probe complete — no pending request, returning result " +
								"to leader + ${accumulatedWaiters.size} coalesced waiter(s)"
					}
					accumulatedWaiters.forEach { it.complete(result) }
					return result
				}

				logger.debug {
					"Probe complete — pending request found, discarding result and re-probing with the " +
							"latest request's block (accumulated ${accumulatedWaiters.size + 1} waiter(s) so far)"
				}
				accumulatedWaiters.add(waiter)
			}
		} catch (e: Throwable) {
			val waiter = synchronized(lock) {
				val w = pendingDeferred
				pendingDeferred = null
				pendingBlock = null
				running = false
				w
			}
			waiter?.let { accumulatedWaiters.add(it) }

			if (e is CancellationException) {
				logger.debug {
					"Leader cancelled after $iteration iteration(s) — " +
							"notifying ${accumulatedWaiters.size} waiter(s) with non-cancellation wrapper"
				}
				val wrapper = LeaderCancelledException(
					"Discovery leader was cancelled — retry by reopening the dialog", e,
				)
				accumulatedWaiters.forEach { it.completeExceptionally(wrapper) }
			} else {
				logger.debug(e) {
					"Leader probe failed after $iteration iteration(s) — " +
							"notifying ${accumulatedWaiters.size} waiter(s)"
				}
				accumulatedWaiters.forEach { it.completeExceptionally(e) }
			}
			throw e
		}
	}

	private companion object {
		val logger = KotlinLogging.logger {}
	}
}

