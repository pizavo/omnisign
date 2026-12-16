package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-path cache of successful PKCS#11 probe results.
 *
 * Populated by [probeLibrary] on a successful out-of-process probe and by [primeCache]
 * when [Pkcs11WarmupService] has a fresh result to share.  Lookups in [probeLibrary]
 * short-circuit any present entry without spawning a subprocess — the hot path that makes
 * a second token-presence check inside the dialog-open flow effectively free.
 *
 * Entries live indefinitely; freshness is enforced by [Pkcs11CacheInvalidator] reacting to
 * PC/SC reader-state events (via [invalidateProbes]), not by a time-based TTL.  Failed or
 * empty probes are deliberately **not** cached so a card inserted mid-session is picked up
 * on the next call; the [Pkcs11CrashBlacklist] handles the "library always crashes" case
 * separately.
 *
 * A probe takes seconds, so a card can be inserted or removed while one runs.  Each
 * [invalidateProbes] therefore starts a new [generation], and a result is cached only while
 * the generation it was probed in is still current: a probe that read the token before the
 * event cannot write the old state back into the cache the event cleared, and the rediscovery
 * the event starts probes the library again instead of finding that state there.
 *
 * Held as a single shared Koin singleton so warmup, the invalidator and the sign-dialog
 * read path all observe one cache instance (the load-bearing identity invariant).
 *
 * @property crashBlacklist Suppresses probing of a path that has crashed past the
 *   threshold within its sliding window; the record decays so a transient SafeNet-style
 *   crash does not disable a healthy library for the JVM lifetime.
 * @property prober Process-isolated probe strategy (default [Pkcs11SubprocessProber]) so a
 *   native crash (SIGSEGV) cannot take down the host JVM; injected for testability.
 */
class Pkcs11ProbeCache(
	private val crashBlacklist: Pkcs11CrashBlacklist = Pkcs11CrashBlacklist(),
	private val prober: Pkcs11Prober = Pkcs11SubprocessProber(),
) {

	private val probeCache = ConcurrentHashMap<String, List<Pkcs11TokenIdentity>>()

	/**
	 * Guards the start of each generation and each write to the cache, so that no
	 * [invalidateProbes] falls between the check of a result's generation and its write.
	 */
	private val lock = Any()

	@Volatile
	private var currentGeneration = 0L

	/**
	 * How many times [invalidateProbes] has cleared the cache.  A caller that probes a library
	 * itself reads it before the probe starts and hands it to [primeCache] with the result.
	 */
	val generation: Long get() = currentGeneration

	/**
	 * Probe a single PKCS#11 library for token identities, using the cache when possible.
	 *
	 * Resolution order:
	 * 1. **Crash blacklist** — if the path has crashed enough times in the current sliding
	 *    window ([Pkcs11CrashBlacklist]), return empty without spawning anything.
	 * 2. **Cache hit** — if a successful probe result is present, return its identities
	 *    without spawning a subprocess.  Freshness is enforced by [Pkcs11CacheInvalidator]
	 *    reacting to PC/SC events.
	 * 3. **Cache miss** — probe out-of-process via [prober].  On non-empty success, populate
	 *    the cache, unless [invalidateProbes] ran while the probe did.  On empty success or
	 *    failure, leave the cache untouched so a later card insertion is picked up on the next
	 *    call.  A probe that crashes is recorded in [crashBlacklist] by the prober, which the
	 *    Koin module hands the same blacklist, so step 1 skips a library that keeps crashing.
	 *
	 * @param libraryPath Absolute path to the PKCS#11 shared library to probe.
	 * @return Token identities found in the library, or an empty list when the library is
	 *   blacklisted, unreachable, the probe times out, or no tokens are inserted.
	 */
	fun probeLibrary(libraryPath: String): List<Pkcs11TokenIdentity> {
		if (crashBlacklist.isCrashed(libraryPath)) {
			logger.debug { "Skipping crashed library '$libraryPath'" }
			return emptyList()
		}
		probeCache[libraryPath]?.let {
			logger.debug { "Probe cache hit for '$libraryPath' (${it.size} identity(-ies))" }
			return it
		}
		val probedIn = currentGeneration
		val identities = prober.probeIdentities(libraryPath)
		store(libraryPath, identities, probedIn)
		return identities
	}

	/**
	 * Insert an externally-computed probe result into the cache.
	 *
	 * Used by [Pkcs11WarmupService] to share its successful warmup probes so the very first
	 * sign-dialog open does not re-spawn subprocesses for libraries warmup just validated.
	 * No-op when [identities] is empty — empty results are never cached, so a freshly
	 * inserted card is still picked up — and when [invalidateProbes] has run since the probe
	 * started, as the token it read may have been removed or replaced since.
	 *
	 * @param libraryPath Absolute path to the PKCS#11 shared library.
	 * @param identities Identities observed during the priming probe.
	 * @param probedIn The [generation] read before the priming probe started.
	 */
	fun primeCache(libraryPath: String, identities: List<Pkcs11TokenIdentity>, probedIn: Long) {
		store(libraryPath, identities, probedIn)
	}

	/**
	 * Drop every cached probe result so the next [probeLibrary] call re-spawns a subprocess,
	 * and start a new [generation], so that no probe still running can cache what it read.
	 *
	 * Used when the set of *present tokens* may have changed but the set of installed
	 * libraries has not — typically a card insertion / removal observed via
	 * [PcscMonitorService.events].
	 */
	fun invalidateProbes() {
		synchronized(lock) {
			currentGeneration++
			probeCache.clear()
		}
		logger.debug { "Probe cache cleared" }
	}

	/**
	 * Snapshot of the current cache contents, for the read-only `getCachedTokens` path.
	 *
	 * @return An immutable copy of `libraryPath -> identities`; never the live map.
	 */
	fun cachedProbes(): Map<String, List<Pkcs11TokenIdentity>> = probeCache.toMap()

	/**
	 * Cache [identities] for [libraryPath] unless they are empty or the [generation] they were
	 * probed in, [probedIn], is no longer current.
	 */
	private fun store(libraryPath: String, identities: List<Pkcs11TokenIdentity>, probedIn: Long) {
		if (identities.isEmpty()) return
		val current = synchronized(lock) {
			(currentGeneration == probedIn).also { if (it) probeCache[libraryPath] = identities }
		}
		logger.debug {
			if (current) {
				"Probe cache holds ${identities.size} identity(-ies) for '$libraryPath'"
			} else {
				"Probe result for '$libraryPath' not cached: the cache was invalidated during the probe"
			}
		}
	}

	private companion object {
		val logger = KotlinLogging.logger {}
	}
}
