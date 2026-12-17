package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * Validates discovered PKCS#11 libraries against a crash blacklist at application startup.
 *
 * Earlier revisions also pre-loaded each safe library in-process via JNA so subsequent slot
 * scans could skip subprocess overhead.  That created a second PKCS#11 consumer alongside
 * SunPKCS11 (which DSS uses for signing) and was a recurring source of subtle interaction
 * bugs.  The current model is **validate-only**: each candidate is probed via subprocess;
 * crashed libraries are recorded in [Pkcs11CrashBlacklist] so [Pkcs11ProbeCache.probeLibrary]
 * skips them on subsequent calls.  All actual token probing now runs out-of-process.
 *
 * Probes run with at most [maxParallelism] concurrently (default `2`) so weak hardware does
 * not thrash on N parallel JVM cold-starts.  Crashes (non-zero exit) are recorded in
 * [Pkcs11CrashBlacklist], which suppresses a library only after it crashes repeatedly and
 * lets the record decay afterwards; **timeouts** are never recorded, as a transient hang
 * during warmup should not disable a healthy library.  A library whose probe timed out is
 * probed once more after the first pass, within the same discovery bracket, so that middleware
 * still loading when the computer has just started is found by the warmup itself.  A library
 * that times out again is not probed again by itself: reading the cache never probes, so its
 * tokens stay unlisted until the next discovery cycle, which a PC/SC card or reader event or a
 * manual rescan ([Pkcs11CacheInvalidator.rescan]) starts.
 *
 * Discovery never blocks on warmup.  Warmup publishes its in-progress state through
 * [Pkcs11DiscoverySignal.discoveryRunning] by wrapping the validation pass, its second probes
 * included, in [Pkcs11DiscoverySignal.beginDiscovery] / [Pkcs11DiscoverySignal.endDiscovery].
 * This lets passive cache readers (notably [DssTokenService]'s sign-dialog path) suspend on
 * the unified discovery signal without having to know which producer is currently running.
 * [launchIn], through which the applications start the warmup, opens that bracket before the
 * warmup's coroutine runs, so that no reader can find the cache before the warmup has begun.
 *
 * @property candidateCollector Enumerates the candidate library paths to validate
 *   ([Pkcs11CandidateCollector]); shared so warmup primes against the same candidate set
 *   the sign dialog will read.
 * @property probeCache The shared probe cache primed with each validated library's identities.
 * @property prober Process-isolated probe runner; each candidate is validated by spawning a
 *   probe subprocess through it.
 * @property crashBlacklist The blacklist updated when a subprocess validation crashes.
 * @property warmupSignal Shared mutable flow that this service writes `true` to upon
 *   completion.  Used internally to short-circuit repeated [warmup] invocations once the
 *   first pass has settled.  Callers that want to react to discovery progress should
 *   observe [Pkcs11DiscoverySignal.discoveryRunning] instead, which covers both warmup and
 *   any subsequent invalidator-launched rediscovery cycles.
 * @property discoverySignal Shared discovery-running signal bracketed around the validation
 *   pass so passive readers see warmup as an in-flight cycle ([Pkcs11DiscoverySignal]).
 * @property appDataPkcs11Dir The drop directory whose PKCS#11 libraries are validated along with
 *   the operating system's and the configured ones, or null to leave a drop directory out. The
 *   module passes [pkcs11DropDir], as it does to [Pkcs11CacheInvalidator], so the CLI, the
 *   desktop app and the server all prime the probe cache for the candidates that every later
 *   rediscovery probes.
 * @property probeTimeout Process-global probe-timeout holder ([Pkcs11ProbeTimeout]); read at
 *   spawn time so each warmup probe honours the configured `pkcs11ProbeTimeoutSeconds`.
 * @property maxParallelism Upper bound on concurrent warmup probes.  Each probe spawns a
 *   fresh JVM subprocess; running too many in parallel on weak hardware causes cold-start
 *   contention and false timeouts.  Defaults to `2`.
 */
class Pkcs11WarmupService(
	private val candidateCollector: Pkcs11CandidateCollector,
	private val probeCache: Pkcs11ProbeCache,
	private val prober: Pkcs11Prober,
	private val crashBlacklist: Pkcs11CrashBlacklist,
	private val warmupSignal: MutableStateFlow<Boolean>,
	private val discoverySignal: Pkcs11DiscoverySignal,
	private val appDataPkcs11Dir: File? = null,
	private val probeTimeout: Pkcs11ProbeTimeout = Pkcs11ProbeTimeout(),
	private val maxParallelism: Int = DEFAULT_MAX_PARALLELISM,
) {

	/**
	 * Start the warmup in [scope], for the configuration [loadConfig] reads, and return its job.
	 *
	 * This is how the CLI, the desktop app and the server start their warmup.  The warmup's
	 * discovery bracket ([Pkcs11DiscoverySignal.beginDiscovery]) opens before this function
	 * returns, not when the coroutine first runs, so that a certificate listing the caller starts
	 * next, such as the CLI's `sign`, waits for the warmup ([DssTokenService.discoverTokens])
	 * instead of reading the probe cache before the warmup has begun to fill it.  The bracket
	 * closes when the job completes: once the warmup has ended or failed, or when it was
	 * cancelled, even before it started.
	 *
	 * A warmup that fails, its configuration's reading included, is logged and marked done in
	 * [warmupSignal], so that a later call returns at once; a cancellation, as when the server
	 * stops, ends it quietly.
	 *
	 * @param scope The scope whose dispatcher runs the warmup.
	 * @param loadConfig Reads the configuration the warmup follows ([warmup]).
	 * @return The warmup's job.
	 */
	fun launchIn(scope: CoroutineScope, loadConfig: suspend () -> AppConfig): Job {
		discoverySignal.beginDiscovery()
		val job = scope.launch {
			try {
				val config = loadConfig()
				logger.info {
					"Launching PKCS#11 background warmup (${config.global.customPkcs11Libraries.size} user lib(s))"
				}
				warmup(config)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				logger.warn(e) {
					"PKCS#11 background warmup failed — no PKCS#11 token is listed until a card or " +
							"reader event or a manual rescan runs discovery again"
				}
				warmupSignal.value = true
			}
		}
		job.invokeOnCompletion { discoverySignal.endDiscovery() }
		return job
	}

	/**
	 * Run the warmup the way [config] configures it: its `pkcs11ProbeTimeoutSeconds` is applied
	 * to [probeTimeout] first, so the warmup's probes and every later probe that reads the same
	 * holder honour it, and its registered PKCS#11 libraries are validated along with the
	 * operating system's and those of the drop directory.
	 *
	 * [launchIn] runs this in the coroutine it starts; the overload that takes the libraries
	 * alone is internal to this module, so no entry point can leave the configured timeout out.
	 *
	 * @param config The configuration whose PKCS#11 settings the warmup follows.
	 */
	suspend fun warmup(config: AppConfig) {
		probeTimeout.update(config.global.pkcs11ProbeTimeoutSeconds)
		warmup(userPkcs11Libraries = config.global.customPkcs11Libraries.map { it.name to it.path })
	}

	/**
	 * Run the bounded-parallel validation pass for all discoverable PKCS#11 libraries.
	 *
	 * Candidate libraries are enumerated from OS-native sources, the drop directory
	 * [appDataPkcs11Dir], and user-supplied paths.  At most [maxParallelism] candidates are
	 * probed in parallel via [Dispatchers.IO]; the remainder queue behind a [Semaphore] permit.
	 * The libraries whose probe timed out are then probed once more, the same way, before the
	 * discovery bracket closes.
	 *
	 * This method is safe to call multiple times — further calls after the first successful
	 * warmup return immediately.
	 *
	 * @param userPkcs11Libraries Additional `(display name, path)` pairs from config.
	 */
	internal suspend fun warmup(userPkcs11Libraries: List<Pair<String, String>> = emptyList()) {
		if (warmupSignal.value) {
			logger.debug { "PKCS#11 warmup already completed — skipping" }
			return
		}

		discoverySignal.beginDiscovery()
		try {
			logger.info {
				"Starting PKCS#11 background warmup (timeout=${probeTimeout.seconds}s, " +
						"maxParallelism=$maxParallelism, dropDir=$appDataPkcs11Dir)"
			}
			val startTime = System.currentTimeMillis()

			val candidates = candidateCollector.collectCandidates(appDataPkcs11Dir, userPkcs11Libraries)

			if (candidates.isEmpty()) {
				logger.info { "No PKCS#11 candidate libraries found — warmup complete" }
				return
			}

			logger.info { "Validating ${candidates.size} PKCS#11 candidate library(-ies): ${candidates.map { it.first }}" }

			val timedOut = validate(candidates, lastAttempt = false)
			if (timedOut.isNotEmpty()) {
				logger.info {
					"Probing ${timedOut.size} PKCS#11 library(-ies) once more whose warmup probe timed out: " +
							"${timedOut.map { it.first }}"
				}
				validate(timedOut, lastAttempt = true)
			}

			val elapsed = System.currentTimeMillis() - startTime
			val crashedCount = candidates.count { (_, path) -> crashBlacklist.isCrashed(path) }
			logger.info {
				"PKCS#11 warmup complete in ${elapsed}ms — " +
						"$crashedCount/${candidates.size} library(-ies) crashed and were blacklisted"
			}
		} finally {
			warmupSignal.value = true
			discoverySignal.endDiscovery()
		}
	}

	/**
	 * Probe each of [candidates] ([warmupSingleLibrary]), at most [maxParallelism] at once, and
	 * return those whose probe timed out.
	 *
	 * @param candidates The `(display name, path)` pairs of the libraries to probe.
	 * @param lastAttempt Whether a library that times out now is not probed again by the warmup.
	 */
	private suspend fun validate(
		candidates: List<Pair<String, String>>,
		lastAttempt: Boolean,
	): List<Pair<String, String>> {
		val gate = Semaphore(maxParallelism)
		return coroutineScope {
			candidates.map { candidate ->
				async(Dispatchers.IO) {
					gate.withPermit {
						candidate.takeIf { (name, path) -> warmupSingleLibrary(name, path, lastAttempt) }
					}
				}
			}.awaitAll().filterNotNull()
		}
	}

	/**
	 * Probe a single library via subprocess and update [crashBlacklist] when it crashes.
	 *
	 * The subprocess is spawned via the injected [Pkcs11Prober] and monitored for completion
	 * within the [probeTimeout] limit.  Exit codes are analyzed to distinguish clean exits,
	 * crashes (SIGSEGV / SIGABRT), and timeouts:
	 *
	 * - **Exit 0** → the library is safe; nothing to record (it stays off the blacklist).
	 * - **Non-zero exit (crash)** → the library crashed during `C_Initialize`; record it via
	 *   [Pkcs11CrashBlacklist.registerCrashed], which suppresses the library only after
	 *   repeated crashes and decays the record afterwards.
	 * - **Timeout (hang)** → the subprocess hung; forcibly kill it but **do not** blacklist.
	 *   Nothing is cached either.  The warmup probes the library once more after its first
	 *   pass; after that [lastAttempt], its tokens stay unlisted until the next discovery cycle
	 *   probes it again.
	 *
	 * @param name Human-readable library display name (for logging).
	 * @param libraryPath Absolute path to the PKCS#11 shared library.
	 * @param lastAttempt Whether this is the warmup's second probe of a library whose first one
	 *   timed out.
	 * @return Whether the probe timed out.
	 */
	private fun warmupSingleLibrary(name: String, libraryPath: String, lastAttempt: Boolean): Boolean {
		logger.debug { "Warmup probing '$name' at '$libraryPath'" }

		val timeoutSeconds = probeTimeout.seconds
		val probedIn = probeCache.generation
		try {
			when (val result = prober.runProbe(libraryPath, timeoutSeconds)) {
				null -> {
					logger.warn { "Cannot resolve probe command for '$name' ('$libraryPath') — skipping warmup" }
				}

				is Pkcs11SubprocessResult.TimedOut -> {
					logger.warn {
						if (lastAttempt) {
							"Warmup subprocess pid=${result.pid} for '$name' ('$libraryPath') timed out again " +
									"after ${timeoutSeconds}s — not probed again until a card or reader event " +
									"or a manual rescan"
						} else {
							"Warmup subprocess pid=${result.pid} for '$name' ('$libraryPath') timed out " +
									"after ${timeoutSeconds}s — probing it once more after the other libraries"
						}
					}
					return true
				}

				is Pkcs11SubprocessResult.Crashed -> {
					val signal = if (result.exitCode > 128) " (${signalName(result.exitCode - 128)})" else ""
					logger.warn {
						buildString {
							append("Warmup subprocess pid=${result.pid} for '$name' ('$libraryPath') ")
							append("exited with code ${result.exitCode}$signal — marking as crashed")
							if (result.stderr.isNotEmpty()) {
								append("\n  stderr: ${result.stderr}")
							}
						}
					}
					crashBlacklist.registerCrashed(libraryPath)
				}

				is Pkcs11SubprocessResult.Success -> {
					val identities = prober.parseIdentities(result.stdout, libraryPath)
					probeCache.primeCache(libraryPath, identities, probedIn)
					logger.info {
						"Warmup validated '$name' — library loads cleanly in subprocess " +
								"(${identities.size} identity(-ies) found)"
					}
				}
			}
		} catch (e: Exception) {
			logger.warn(e) { "Warmup failed for '$name' ('$libraryPath') — marking as crashed" }
			crashBlacklist.registerCrashed(libraryPath)
		}
		return false
	}

	private companion object {
		val logger = KotlinLogging.logger {}

		/**
		 * Default ceiling on concurrent warmup probes.  Each probe spawns a fresh JVM
		 * subprocess; capping concurrency at `2` keeps throughput reasonable on strong
		 * hardware while avoiding cold-start contention on weak machines.
		 */
		const val DEFAULT_MAX_PARALLELISM = 2
	}
}
