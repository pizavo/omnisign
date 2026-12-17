package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Records PKCS#11 libraries that have crashed in a probe subprocess so [Pkcs11Discoverer]
 * can skip the next probe attempt — but only for as long as the crashes look genuine.
 *
 * Earlier revisions used a permanent set: a single SIGSEGV during warmup blacklisted the
 * library for the rest of the JVM session.  Combined with SafeNet's documented instability
 * under contention (multiple subprocesses calling `C_Initialize` concurrently can fail one
 * at random), the practical effect was that the user's eToken would intermittently
 * disappear from the dialog and stay missing until the app was restarted.
 *
 * The current model is **count-thresholded with a window that each crash renews**:
 *
 * - The first crash for a path starts a fresh record.
 * - A crash within [crashWindow] of the one before it increments the record's counter and
 *   starts the window again from itself, so crashes that come no further apart than the
 *   window add up however long the series runs.
 * - A path is considered crashed only after [crashThreshold] such crashes.
 * - Once [crashWindow] elapses after the last crash without a further one, the record decays
 *   to fresh state on the next read or write — a transient flake never poisons the lib
 *   forever, and a suppressed library is probed again a full window after its last crash.
 *
 * **Timeouts are intentionally not blacklisted** — see [Pkcs11WarmupService.warmupSingleLibrary].
 * A transient hang during warmup should not disable a healthy library; the next discovery
 * cycle, which a PC/SC card or reader event or a manual rescan starts, probes it again.
 *
 * Thread-safety: [ConcurrentHashMap.compute] is atomic, so concurrent calls to
 * [registerCrashed] and [isCrashed] cannot corrupt the per-path record.
 *
 * **Population.**  [Pkcs11WarmupService] records the crashes of its validation probes, and
 * [Pkcs11SubprocessProber.probeIdentities] those of the probes that discovery, a "Rescan
 * tokens" and a token-presence check run through [Pkcs11ProbeCache.probeLibrary], which
 * consults [isCrashed] first.  The crashes add up whichever path saw them, so a library that
 * crashes on every probe is suppressed once it has crashed [crashThreshold] times within the
 * window, rather than spawning a crashing probe subprocess on every discovery cycle.  The
 * diagnostics report's probes record nothing.  Recovery is by the decay window **alone**:
 * there is deliberately no manual force-clear wired into rescan, as the remedy for a
 * persistently broken library is to repair the middleware, not to bypass the window.
 *
 * @param crashWindow How long after a crash its record lasts: a crash within it of the one
 *   before is counted with it, and a record without a crash for this long decays.  Defaults
 *   to 5 minutes — long enough for warmup-vs-discovery contention to settle, short enough
 *   that a real re-test after a couple of dialog opens still sees a fresh record.
 * @param crashThreshold Number of crashes, each within the window of the one before, required
 *   to suppress further probes.  Defaults to `3` so a single SIGSEGV — almost certainly a
 *   transient — does not silently disable the library.
 * @param clock Time source.  Defaults to [Clock.System]; tests inject a virtual clock to
 *   advance time deterministically.
 */
class Pkcs11CrashBlacklist(
	private val crashWindow: Duration = DEFAULT_CRASH_WINDOW,
	private val crashThreshold: Int = DEFAULT_CRASH_THRESHOLD,
	private val clock: Clock = Clock.System,
) {

	/**
	 * Per-path crash bookkeeping: when the last crash happened and how many crashes the
	 * series it ends holds.
	 *
	 * @property lastCrash Timestamp of the latest crash, from which the window runs.
	 * @property count Crashes in the series, each within [crashWindow] of the one before.
	 */
	private data class CrashRecord(val lastCrash: Instant, val count: Int)

	private val records = ConcurrentHashMap<String, CrashRecord>()

	/**
	 * Record one crash for [libraryPath].
	 *
	 * Called by [Pkcs11WarmupService] and [Pkcs11SubprocessProber.probeIdentities] when a probe
	 * subprocess exits with a non-zero code.  When the last crash recorded is more than
	 * [crashWindow] ago, the record is reset and the count starts at 1; otherwise the count is
	 * incremented.  Either way the window runs again from this crash.
	 *
	 * @param libraryPath Absolute path to the PKCS#11 shared library.
	 */
	fun registerCrashed(libraryPath: String) {
		val now = clock.now()
		val updated = records.compute(libraryPath) { _, prev ->
			if (prev == null || now - prev.lastCrash > crashWindow) {
				CrashRecord(lastCrash = now, count = 1)
			} else {
				CrashRecord(lastCrash = now, count = prev.count + 1)
			}
		}
		logger.debug {
			"Crash recorded for '$libraryPath' " +
					"(count=${updated?.count}/${crashThreshold} within ${crashWindow.inWholeMinutes}m)"
		}
	}

	/**
	 * Whether [libraryPath] has crashed often enough, each crash within [crashWindow] of the one
	 * before and the last within [crashWindow] of now, to be skipped.
	 *
	 * Stale records (whose last crash is older than [crashWindow]) are pruned on read so the
	 * next probe attempt starts fresh — important for SafeNet-style middleware that crashes
	 * intermittently under contention but recovers cleanly once the contention dissipates.
	 *
	 * @param libraryPath Absolute path to the PKCS#11 shared library.
	 */
	fun isCrashed(libraryPath: String): Boolean {
		val record = records[libraryPath] ?: return false
		val now = clock.now()
		if (now - record.lastCrash > crashWindow) {
			records.remove(libraryPath, record)
			return false
		}
		return record.count >= crashThreshold
	}

	private companion object {
		val logger = KotlinLogging.logger {}

		/**
		 * Default window after a crash within which the next crash is counted with it.
		 *
		 * 5 minutes covers the worst case where startup warmup contention plus the very
		 * first dialog open happen close together, while still allowing a calm later dialog
		 * open to see a fresh record.
		 */
		val DEFAULT_CRASH_WINDOW = 5.minutes

		/**
		 * Default number of crashes inside the window required to suppress further probes.
		 */
		const val DEFAULT_CRASH_THRESHOLD = 3
	}
}
