package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Cross-platform PC/SC reader-state observer built on `javax.smartcardio`.
 *
 * Two responsibilities:
 *
 * 1. **Synchronous snapshot** via [currentReaders] — used by [Pkcs11DiagnosticsService] and
 *    any caller that just needs to know which readers exist *right now*.
 * 2. **Asynchronous event stream** via [events] — a hot [SharedFlow] backed by a daemon
 *    coroutine that loops on [CardTerminals.waitForChange] and emits [PcscEvent] values for
 *    every observed change.
 *
 * The service degrades quietly while the platform PC/SC stack is unreachable (e.g. `pcscd`
 * is not running on Linux, the Windows *Smart Card* service is stopped because no reader is
 * attached, or no smart-card driver is installed).  In that case [currentReaders] returns an
 * empty list and [events] emits nothing, so diagnostics still render gracefully; the watcher
 * keeps trying to open the readers, and emits their events once the stack can be reached.
 *
 * A stack that can be reached may still not answer, when the smart-card service, a reader's
 * driver or a card hangs.  Every call to it is therefore given up after a limit, which is
 * logged once ([PcscCalls]): [currentReaders] then returns no readers, and the watcher asks
 * again every few seconds, keeping what it last knew of the readers, so that none is taken for
 * unplugged and what has changed meanwhile is reported once the stack answers.
 *
 * The event coroutine runs on a [SupervisorJob] tied to a private scope so individual loop
 * failures don't propagate up.  The loop survives a stack that goes away and comes back, but
 * a failure it cannot classify ends it: it logs the failure and exits, leaving
 * [currentReaders] functional, and is not restarted.
 *
 * @property recovery Recovers the JDK process-wide PC/SC context after the
 *   `sun.security.smartcardio` stale-context defect so [currentReaders] and the watch
 *   loop resume within the same JVM session instead of degrading until restart.  See
 *   [PcscContextRecovery].
 * @property terminalsProvider Opens the readers, returning `null` while the PC/SC stack
 *   cannot be reached.  It is called anew by every [currentReaders], after every context
 *   reset and on every retry while the stack is unreachable.  Defaults to
 *   [PcscContextRecovery.openTerminals], which builds a new terminal factory on each call;
 *   tests inject a fake [CardTerminals].
 * @property pollTimeoutMillis How long [CardTerminals.waitForChange] blocks per iteration
 *   before re-polling.  The JDK's wait watches only the readers present when it starts, so a
 *   reader plugged in meanwhile is noticed when the wait ends: this bounds how late.  Defaults
 *   to 2 seconds, the interval at which the loop polls while no reader exists.
 * @property scope Coroutine scope the background watcher runs on.  Defaults to a private
 *   [SupervisorJob]-backed [Dispatchers.IO] scope so collector failures never propagate
 *   and the daemon threads don't keep the JVM alive; tests override with a `TestScope`
 *   so the no-readers poll can be advanced in virtual time.
 * @param callLimit How long a call to the PC/SC stack may take before it is given up, on top of
 *   [pollTimeoutMillis] for one that waits.  Defaults to ten seconds, the limit of
 *   [Pkcs11PcscCalaisResolver] too.
 */
class PcscMonitorService(
	private val recovery: PcscContextRecovery = PcscContextRecovery(),
	private val terminalsProvider: () -> CardTerminals? = recovery::openTerminals,
	private val pollTimeoutMillis: Long = DEFAULT_POLL_TIMEOUT_MILLIS,
	private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
	callLimit: Duration = PcscCalls.DEFAULT_LIMIT,
) : AutoCloseable {

	private val calls = PcscCalls(callLimit)

	private val _events = MutableSharedFlow<PcscEvent>(
		replay = 0,
		extraBufferCapacity = EVENTS_BUFFER_CAPACITY,
	)

	@Volatile
	private var watcher: Job? = null

	/**
	 * Cancel the background watcher coroutine.
	 *
	 * The watcher checks for cancellation on every turn of its loop, so it ends as soon as
	 * the [CardTerminals.waitForChange] it is blocked in returns, at most [pollTimeoutMillis]
	 * later, or at once while it pauses between polls.  A call that hangs holds it up only until
	 * the call is given up, and is left to a daemon thread.  After [close] the service can no
	 * longer emit events — [events] subscribers see no further values and the snapshot path
	 * ([currentReaders]) still works because it does not depend on the watcher.
	 *
	 * Only the server calls this, when its application stops, the teardown of a
	 * `testApplication` included, so that the watcher does not outlive it.  The desktop app
	 * never does: its watcher runs on the daemon threads of [Dispatchers.IO], which end with
	 * the JVM.  Safe to call multiple times; cancelling an already-cancelled scope is a
	 * no-op.
	 */
	override fun close() {
		scope.cancel()
	}

	/**
	 * Hot stream of reader-state changes.  Subscribers automatically start the background
	 * watcher on first collection; collecting again from a second site shares the same
	 * watcher.  No replay buffer — late subscribers see only events emitted after they
	 * subscribed.
	 */
	val events: SharedFlow<PcscEvent>
		get() {
			ensureWatcherRunning()
			return _events.asSharedFlow()
		}

	/**
	 * Synchronous snapshot of every reader visible to the PC/SC subsystem right now.
	 *
	 * Returns an empty list when the PC/SC stack is unreachable or does not answer in time, or no
	 * readers are present.  A reader that does not say in time whether it holds a card is listed as
	 * holding none, and a card that does not answer in time without its ATR.
	 * Never throws — diagnostic and UI callers can rely on this for graceful rendering.
	 */
	fun currentReaders(): List<PcscReader> {
		return runCatching {
			withStaleContextRecovery {
				val terminals = calls.within(OPENING) { terminalsProvider() }
				terminals?.let { calls.within(LISTING) { it.list() } }?.map { it.snapshot() } ?: emptyList()
			}
		}.onFailure { logger.debug(it) { "PC/SC reader enumeration failed" } }
			.getOrDefault(emptyList())
	}

	/**
	 * Run [block]; if it fails with the JDK stale-PC/SC-context signature, reset the
	 * context via [recovery] and run [block] exactly once more.  Any other failure, or
	 * one that survives the reset, propagates to the caller's own handling.
	 *
	 * @param block The `javax.smartcardio` operation to run, retryable after a reset.
	 * @return [block]'s result, from the first attempt or the post-reset retry.
	 */
	private fun <T> withStaleContextRecovery(block: () -> T): T {
		return try {
			block()
		} catch (e: Exception) {
			if (e !is PcscNotAnsweringException && recovery.isStaleContext(e) && resetContext()) {
				logger.info { "PC/SC stale context reset — retrying the failed reader operation once" }
				block()
			} else {
				throw e
			}
		}
	}

	/** Reset the PC/SC context through [recovery], and return whether it did ([PcscContextRecovery.resetContext]). */
	private fun resetContext(): Boolean = calls.within("resetting the context") { recovery.resetContext() }

	/**
	 * Lazily starts a single background coroutine that loops on [CardTerminals.waitForChange]
	 * and emits [PcscEvent] values via [_events].  Idempotent — repeated calls reuse the
	 * existing watcher.  The readers are opened in that coroutine, so that a PC/SC stack that does
	 * not answer holds up no subscriber.
	 */
	private fun ensureWatcherRunning() {
		val current = watcher
		if (current != null && current.isActive) return
		synchronized(this) {
			val rechecked = watcher
			if (rechecked != null && rechecked.isActive) return
			watcher = scope.launch { runWatchLoop() }
		}
	}

	/**
	 * Open the readers for [runWatchLoop] and take the first snapshot, which its events are measured
	 * against, or return `null` when the PC/SC stack cannot be reached or does not answer.  Either is
	 * logged at INFO.
	 */
	private fun firstReaders(): Pair<CardTerminals, Map<String, PcscReader>>? {
		val opened = try {
			acquireTerminals()?.let { it to snapshot(it, emptyMap()) }
		} catch (_: PcscNotAnsweringException) {
			null
		}
		if (opened == null) {
			logger.info {
				"PC/SC monitor: PC/SC stack unreachable — watcher starting anyway, retrying every " +
					"$RECOVERY_BACKOFF_MILLIS ms until the smart-card service can be reached"
			}
		} else {
			logger.info {
				"PC/SC monitor: watcher starting — initial reader count=${opened.second.size}, " +
					"names=${opened.second.keys}"
			}
		}
		return opened
	}

	/**
	 * Watch loop: poll the current state of every terminal, compare against the prior
	 * snapshot, emit diff events.  Uses [CardTerminals.waitForChange] when supported so
	 * the loop blocks until the OS reports a change rather than busy-polling.
	 *
	 * While no terminals are open, because the PC/SC stack could not be reached at the start
	 * or after a context reset, the loop waits [RECOVERY_BACKOFF_MILLIS], asks
	 * [terminalsProvider] again, and once the readers open, emits every difference from the
	 * last snapshot it took, so that the reader whose arrival started the smart-card service
	 * triggers rediscovery.
	 *
	 * A call that is given up as the stack does not answer ([PcscNotAnsweringException]) ends the
	 * turn, and the loop goes on in the same way: the terminals are opened anew, since the JDK lets
	 * no call pass another one that hangs on the same terminals, and the last snapshot stays the
	 * one that changes are measured against.  While a wait hangs and the listing answers, each
	 * attempt thus stands in for the wait.
	 *
	 * [CardTerminals.waitForChange] failures are classified into three cases so the
	 * watcher survives the conditions that previously killed it:
	 *
	 * - **Stale context** (`SCARD_E_NO_SERVICE` / `SCARD_E_SERVICE_STOPPED` /
	 *   `SCARD_E_INVALID_HANDLE`, or Windows' `WINDOWS_ERROR_INVALID_HANDLE`; see
	 *   [PcscContextRecovery.isStaleContext]): the JDK's process-wide context is dead.  Reset it via
	 *   [recovery], open the readers anew, then **emit any reader-state change that
	 *   occurred during the stale window** before resuming — a hot-plug there is
	 *   invisible to [CardTerminals.waitForChange], so without this it would be silently
	 *   absorbed into the new baseline and never trigger rediscovery.  When the readers
	 *   cannot be opened yet, the loop waits for the stack as above; when the context cannot
	 *   be reset at all, it stops.
	 * - **No readers** ([isEmptyReaderSet]): the context is healthy but the reader set is
	 *   empty, so [CardTerminals.waitForChange] cannot block on it.  Degrade to a
	 *   fixed-interval snapshot poll ([emitSnapshotDiff] + [NO_READERS_POLL_INTERVAL_MILLIS])
	 *   so a hot-insert from a no-reader start is still detected; the next loop turn resumes
	 *   the event-driven wait once a reader exists, or routes to the stale path if the
	 *   service has since stopped.
	 * - **Anything else**: terminate the loop as before.
	 *
	 * A wait that ends without a failure is followed by a cheap check of which readers exist
	 * and which hold a card ([presence]), which connects to no card.  Only when that check
	 * differs from the last snapshot, or the wait reported a change, does the loop take a full
	 * [snapshot], which connects to each card present to read its ATR, and emit the difference.
	 * The JDK's wait does not see a reader plugged in after it started, so this check is what
	 * reports such a reader, at most [pollTimeoutMillis] later.
	 *
	 * The loop checks on every turn whether its coroutine has been cancelled ([close]), since
	 * a turn whose [CardTerminals.waitForChange] reports no change, or whose events fit in the
	 * buffer, never suspends; a cancellation that ends a pause is passed on rather than logged
	 * as a failure.
	 */
	private suspend fun runWatchLoop() {
		try {
			val first = firstReaders()
			var terminals = first?.first
			var previous = first?.second.orEmpty()
			while (currentCoroutineContext().isActive) {
				try {
					val watched = terminals
					if (watched == null) {
						delay(RECOVERY_BACKOFF_MILLIS.milliseconds)
						terminals = acquireTerminals()?.also {
							previous = emitSnapshotDiff(it, previous)
							if (!calls.anyHanging) {
								logger.info { "PC/SC monitor: PC/SC stack reachable — watching its readers" }
							}
						}
						continue
					}
					val poll = runCatching {
						calls.within(WAITING, waiting = pollTimeoutMillis.milliseconds) {
							watched.waitForChange(pollTimeoutMillis)
						}
					}
					val failure = poll.exceptionOrNull()
					when {
						failure is PcscNotAnsweringException -> throw failure

						failure != null && recovery.isStaleContext(failure) -> {
							logger.info {
								"PC/SC watcher hit a stale context ($failure) — resetting and rebuilding the " +
									"reader watcher"
							}
							if (!resetContext()) {
								logger.warn {
									"PC/SC watcher could not recover the context; reader-state events will not " +
										"resume until restart"
								}
								return
							}
							delay(RECOVERY_BACKOFF_MILLIS.milliseconds)
							terminals = acquireTerminals()?.also {
								val postReset = snapshot(it, previous)
								if (postReset != previous) {
									logStaleResetRecovery(previous, postReset)
									emitDiff(previous, postReset)
								}
								previous = postReset
							}
						}

						failure != null && isEmptyReaderSet(failure) -> {
							previous = emitSnapshotDiff(watched, previous)
							delay(NO_READERS_POLL_INTERVAL_MILLIS)
						}

						failure != null -> {
							logger.warn(failure) { "PC/SC watcher loop terminated; PCSCEvent flow will no longer emit" }
							return
						}

						else -> {
							val changed = poll.getOrDefault(false) ||
								presence(watched, previous) != previous.mapValues { it.value.cardPresent }
							if (changed) previous = emitSnapshotDiff(watched, previous)
						}
					}
				} catch (_: PcscNotAnsweringException) {
					terminals = null
				}
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Throwable) {
			logger.warn(e) { "PC/SC watcher loop terminated; PCSCEvent flow will no longer emit" }
		}
	}

	/**
	 * Whether a [CardTerminals.waitForChange] failure means that the reader set is empty
	 * rather than that the context is broken: the PC/SC
	 * [PcscContextRecovery.NO_READERS_AVAILABLE] code anywhere in its `cause` chain, or the
	 * [IllegalStateException] the JDK throws when the reader list it has just read is empty.
	 *
	 * @param failure The throwable [CardTerminals.waitForChange] threw.
	 * @return `true` when the watch loop should poll snapshots until a reader appears.
	 */
	private fun isEmptyReaderSet(failure: Throwable): Boolean =
		failure is IllegalStateException ||
			recovery.causeChainContains(failure, PcscContextRecovery.NO_READERS_AVAILABLE)

	/**
	 * Take a fresh [snapshot] and emit a [PcscEvent] for every difference from
	 * [previous].
	 *
	 * Used by the no-readers polling branch of [runWatchLoop], where the event-driven
	 * [CardTerminals.waitForChange] cannot fire while the reader set is empty, so a hot-insert
	 * is observed only by comparing successive snapshots here, and by its event-driven branch
	 * once a wait or the [presence] check has seen a change.
	 *
	 * @param terminals The terminals to snapshot.
	 * @param previous The prior snapshot to diff against.
	 * @return the snapshot just taken, to become the loop's new baseline.
	 * @throws PcscNotAnsweringException When the readers are not listed in time; nothing is emitted then.
	 */
	private suspend fun emitSnapshotDiff(
		terminals: CardTerminals,
		previous: Map<String, PcscReader>,
	): Map<String, PcscReader> {
		val current = snapshot(terminals, previous)
		if (current != previous) emitDiff(previous, current)
		return current
	}

	/**
	 * Log, at INFO, the reader-set change that the stale-context recovery branch is
	 * about to re-emit.
	 *
	 * A non-empty change here means a card/reader was inserted or removed *while the JDK
	 * PC/SC context was stale*: [CardTerminals.waitForChange] cannot report a change
	 * that occurred during its own failure, so the stale-recovery branch detects it by
	 * snapshot diff and emits the corresponding [PcscEvent] itself (driving
	 * [Pkcs11CacheInvalidator] rediscovery) instead of silently absorbing it into the
	 * new baseline.  Logged so this recovery is observable in the field.  The caller
	 * invokes this only when the diff is non-empty.
	 *
	 * @param before The reader snapshot from before the stale-context reset.
	 * @param after The reader snapshot taken immediately after the reset rebuilt the
	 *   terminals.
	 */
	private fun logStaleResetRecovery(
		before: Map<String, PcscReader>,
		after: Map<String, PcscReader>,
	) {
		val appeared = after.keys - before.keys
		val vanished = before.keys - after.keys
		val cardChanged = after.keys.intersect(before.keys)
			.filter { before.getValue(it).cardPresent != after.getValue(it).cardPresent }
		logger.info {
			"PC/SC stale-context reset recovered a reader change that occurred during the " +
				"stale window — appeared=$appeared vanished=$vanished cardStateChanged=$cardChanged; " +
				"emitting the event now so rediscovery runs without a manual rescan"
		}
	}

	/**
	 * Open the readers through [terminalsProvider], or return `null` when it fails or the
	 * PC/SC stack cannot be reached.
	 *
	 * @throws PcscNotAnsweringException When the readers do not open in time.
	 */
	private fun acquireTerminals(): CardTerminals? =
		calls.within(OPENING) { runCatching { terminalsProvider() }.getOrNull() }

	/**
	 * Read which readers exist and whether each holds a card, without connecting to any card:
	 * the check [runWatchLoop] makes after each wait before it takes a full [snapshot].
	 * Returns an empty map when enumeration fails, as [snapshot] does, and reports a reader
	 * whose card presence cannot be read as holding none, and one that does not answer in time as
	 * it was in [previous], as [snapshot] does.
	 *
	 * @throws PcscNotAnsweringException When the readers are not listed in time.
	 */
	private fun presence(terminals: CardTerminals, previous: Map<String, PcscReader>): Map<String, Boolean> =
		readersOf(terminals).associate { it.name to (it.holdsCard() ?: (previous[it.name]?.cardPresent == true)) }

	/**
	 * Read the current snapshot of every reader.  Returns an empty map when enumeration
	 * fails so the diff logic still works (it just looks like every reader disappeared,
	 * which is the right semantic in that case).  A reader that does not say in time whether it
	 * holds a card stays as it was in [previous].
	 *
	 * @throws PcscNotAnsweringException When the readers are not listed in time.
	 */
	private fun snapshot(terminals: CardTerminals, previous: Map<String, PcscReader>): Map<String, PcscReader> =
		readersOf(terminals).associate { it.name to it.snapshot(previous[it.name]) }

	/**
	 * The readers [terminals] list, or none when listing them fails.
	 *
	 * @throws PcscNotAnsweringException When they are not listed in time.
	 */
	private fun readersOf(terminals: CardTerminals): List<CardTerminal> =
		calls.within(LISTING) { runCatching { terminals.list() }.getOrDefault(emptyList()) }

	/**
	 * Emit one [PcscEvent] for each difference between [previous] and [current] snapshots.
	 *
	 * Order: disconnections first (so subscribers see the removed-reader event before any
	 * new one with the same name appears), then connections, then card insertions/removals.
	 */
	private suspend fun emitDiff(previous: Map<String, PcscReader>, current: Map<String, PcscReader>) {
		for (name in previous.keys - current.keys) {
			_events.emit(PcscEvent.ReaderDisconnected(name))
		}
		for (name in current.keys - previous.keys) {
			_events.emit(PcscEvent.ReaderConnected(name))
		}
		for (name in current.keys.intersect(previous.keys)) {
			val before = previous.getValue(name)
			val now = current.getValue(name)
			when {
				!before.cardPresent && now.cardPresent -> _events.emit(PcscEvent.CardInserted(now))
				before.cardPresent && !now.cardPresent -> _events.emit(PcscEvent.CardRemoved(now))
				else -> Unit
			}
		}
	}

	/**
	 * Snapshot a single [CardTerminal]: read its name and card-presence flag.
	 *
	 * Reading the ATR requires opening a connection, which can fail or block on a card in
	 * mute / locked state — so this method tolerates failure, gives up on a card that does not
	 * answer in time, and returns `atrHex = null` rather than propagating.  Card-present detection
	 * still works without ATR.
	 *
	 * @param earlier The reader as it was, which is returned when it does not say in time whether it
	 *   holds a card, or `null` when it was not there; it then counts as holding none.
	 */
	private fun CardTerminal.snapshot(earlier: PcscReader? = null): PcscReader {
		val present = holdsCard() ?: return earlier ?: PcscReader(name, cardPresent = false, atrHex = null)
		val atr = if (present) {
			runCatching {
				calls.within("reading the card in '$name'") {
					val card = connect("*")
					try {
						card.atr.bytes.joinToString("") { "%02X".format(it) }
					} finally {
						runCatching { card.disconnect(false) }
					}
				}
			}.getOrNull()
		} else null
		return PcscReader(name, present, atr)
	}

	/**
	 * Whether this reader holds a card, `false` when that cannot be read, or `null` when it does not
	 * answer in time.
	 */
	private fun CardTerminal.holdsCard(): Boolean? =
		try {
			calls.within("asking '$name' for a card") { runCatching { isCardPresent }.getOrDefault(false) }
		} catch (_: PcscNotAnsweringException) {
			null
		}

	private companion object {
		val logger = KotlinLogging.logger {}

		/** The call that opens the readers, as [PcscCalls] knows and logs it. */
		const val OPENING = "opening the readers"

		/** The call that lists the readers, as [PcscCalls] knows and logs it. */
		const val LISTING = "listing the readers"

		/** The call that waits for a card to be inserted or removed, as [PcscCalls] knows and logs it. */
		const val WAITING = "waiting for a card"

		/**
		 * Default poll timeout for [CardTerminals.waitForChange].  The JDK waits only on the
		 * readers listed when the wait starts, so a reader plugged in during it is seen when it
		 * ends; as short as the no-readers poll ([NO_READERS_POLL_INTERVAL_MILLIS]), so that a
		 * reader added beside another is noticed as soon as the first reader of all.  Each
		 * turn then costs a reader listing and a presence check, not a connection to each card.
		 */
		const val DEFAULT_POLL_TIMEOUT_MILLIS = 2_000L

		/**
		 * Pause before each attempt of the watch loop to open the readers: after a
		 * stale-context reset, and between attempts while the PC/SC stack cannot be reached.
		 * Bounds the loop to one attempt every couple of seconds when the smart-card service
		 * is genuinely down, instead of hot-spinning on a context that cannot yet be
		 * re-established.
		 */
		const val RECOVERY_BACKOFF_MILLIS = 2_000L

		/**
		 * Snapshot-poll interval used by [runWatchLoop] while the reader set is empty
		 * (`SCARD_E_NO_READERS_AVAILABLE`), where [CardTerminals.waitForChange] cannot
		 * block.  Short enough that a hot-insert from a cold start is picked up
		 * promptly; long enough not to busy-poll an empty PC/SC subsystem.
		 */
		const val NO_READERS_POLL_INTERVAL_MILLIS = 2_000L

		/**
		 * Buffer capacity on the events flow.  Small because typical reader-state changes
		 * are infrequent and subscribers are expected to be reactive UI code.
		 */
		const val EVENTS_BUFFER_CAPACITY = 16
	}
}
