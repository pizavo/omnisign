package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.repository.DssServiceFactory
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.hours

private val logger = KotlinLogging.logger {}

/**
 * Drives the single, process-global trusted-list refresh cycle.
 *
 * Started once per long-running host (desktop, server) on a background coroutine.
 * It is deliberately never started by the one-shot CLI, which relies on the
 * registry's offline-first lazy path instead.
 *
 * The cycle is coherent: every retained trusted source is refreshed together on
 * one heartbeat derived from the process-global
 * `GlobalConfig.trustedListRefreshIntervalHours`, so a lazily-acquired profile
 * list can never drift out of phase with the shared EU LOTL.
 *
 * @property factory The shared [DssServiceFactory] whose
 *   [TrustedSourceRegistry][cz.pizavo.omnisign.data.repository.TrustedSourceRegistry] is warmed
 *   and refreshed.
 * @property configRepository Source of the active configuration: the global
 *   refresh interval and the set of profiles to warm.
 */
class TrustedListRefreshScheduler(
	private val factory: DssServiceFactory,
	private val configRepository: ConfigRepository,
) {

	/** The proxy setting [prime] last made current, which the checks [run] makes compare against. */
	private val appliedProxy = AtomicReference<HttpProxyConfig?>(null)

	/**
	 * Warm every distinct trusted source once (offline-first), then online-refresh
	 * them all as a coherent set on each interval tick until the calling coroutine
	 * is cancelled.
	 *
	 * The first online refresh is deferred a full interval on purpose: the warmup
	 * has just loaded the sources, so refreshing immediately would only re-process
	 * (re-canonicalize/re-digest) data we already have, adding a redundant CPU
	 * pass at the worst moment — startup.
	 *
	 * The exception is failure: when a source did not load, or could not download one of
	 * its lists and goes on with an older copy (offline at startup, or a temporarily
	 * unreachable source), the next refresh is retried after a short
	 * [RETRY_INTERVAL_MS] for up to [MAX_FAST_RETRIES] attempts,
	 * so a reconnected host recovers within minutes instead of a full interval. A
	 * source that stays unreachable then falls back to the normal cadence rather than
	 * being hammered; the user can still force a refresh in the meantime.
	 *
	 * The wait is taken in steps of at most [CONFIGURATION_CHECK_INTERVAL_MS], after each of which
	 * the configuration is read and primed again, so that a change saved meanwhile applies within
	 * minutes, without a restart: a new interval shortens or lengthens the wait under way, counted
	 * from the last refresh, and the sources the configuration uses are acquired and the ones it
	 * dropped let go of. A check that fails leaves the cycle as it was (see [primeAgain]).
	 *
	 * Suspends for the lifetime of the host; launch it in a background scope. The
	 * shared refresh executor is released when the coroutine completes.
	 */
	suspend fun run() {
		try {
			var configuredInterval = prime()
			var fastRetries = 0
			var incompleteTrust = factory.hasIncompleteTrustedSources()
			var waited = 0L
			while (true) {
				val remaining = nextRefreshDelay(incompleteTrust, fastRetries, configuredInterval) - waited
				if (remaining > 0) {
					val step = remaining.coerceAtMost(CONFIGURATION_CHECK_INTERVAL_MS)
					delay(step)
					waited += step
					configuredInterval = primeAgain(configuredInterval)
					incompleteTrust = factory.hasIncompleteTrustedSources()
					continue
				}
				coroutineContext.ensureActive()
				factory.refreshTrustedSources()
				waited = 0
				incompleteTrust = factory.hasIncompleteTrustedSources()
				fastRetries = if (incompleteTrust) fastRetries + 1 else 0
			}
		} finally {
			factory.shutdownTrustedSources()
		}
	}

	/**
	 * The delay before the next refresh: a short [RETRY_INTERVAL_MS] (never longer
	 * than [configuredInterval]) while trust is [incompleteTrust] and fewer than
	 * [MAX_FAST_RETRIES] fast retries have run — so a transient failure recovers within
	 * minutes — otherwise the full [configuredInterval], so a persistently unreachable source is
	 * not hammered.
	 *
	 * @param incompleteTrust Whether a retained source currently holds no trust (failed to load), or
	 *   goes on with an older copy of a list it could not download.
	 * @param fastRetries How many consecutive fast retries have already run without recovering.
	 * @param configuredInterval The normal refresh interval, in milliseconds.
	 */
	internal fun nextRefreshDelay(incompleteTrust: Boolean, fastRetries: Int, configuredInterval: Long): Long =
		if (incompleteTrust && fastRetries < MAX_FAST_RETRIES) {
			RETRY_INTERVAL_MS.coerceAtMost(configuredInterval)
		} else {
			configuredInterval
		}

	/**
	 * Trigger an immediate, out-of-cycle **hard** refresh of every distinct
	 * trusted source and suspend until it completes.
	 *
	 * Used by the desktop "Refresh now" control and the CLI `config tl refresh`
	 * command. Unlike the scheduled cycle this forces a real network re-download
	 * regardless of cache freshness (the user explicitly asked for fresh data),
	 * after priming so a freshly added profile's lists are picked up even if they
	 * were never warmed.
	 *
	 * @return The sources the hard refresh could not refresh, or `null` when it
	 *   refreshed every one of them. A source that failed only while priming but
	 *   then refreshed is not among them.
	 * @throws Exception when the refresh cannot run at all, after logging it as one ERROR line. Its
	 *   stack trace is logged at DEBUG, so a caller that reports the error itself, such as the CLI,
	 *   does not print the trace under its own message by default.
	 */
	suspend fun refreshNow(): TrustedListRefreshFailure? {
		logger.info { "Manual hard trusted-list refresh requested" }
		try {
			prime()
			val failure = factory.forceRefreshTrustedSources()
			logger.info { "Manual hard trusted-list refresh completed" }
			return failure
		} catch (e: Exception) {
			logger.error { "Manual hard trusted-list refresh failed: $e" }
			logger.debug(e) { "Stack trace of the failed manual trusted-list refresh" }
			throw e
		}
	}

	/**
	 * Apply the configured refresh interval and ensure every distinct trusted
	 * source is acquired (offline-first), letting go of the sources the configuration
	 * no longer uses. Shared by [run] and [refreshNow].
	 *
	 * The interval is raised to at least [MIN_INTERVAL_HOURS] and converted to milliseconds through
	 * [kotlin.time.Duration], which saturates at [Long.MAX_VALUE] where multiplying the hours would
	 * wrap round: a wrapped negative interval would run the refreshes back to back over a cache that
	 * never expires, and a wrapped tiny one would refresh back to back. An interval too long to count
	 * in milliseconds therefore leaves the lists without a scheduled refresh, as it asks.
	 *
	 * It also makes the configured proxy the proxy of the downloads ([DssServiceFactory.configureProxy]).
	 * The start and [refreshNow] do so each time, which reads a stored proxy password again; the
	 * checks [run] makes while it waits only when the proxy setting changed, so as not to read the
	 * credential store every few minutes.
	 *
	 * @param announce Whether to log what is warmed at INFO, as the start and [refreshNow] do; the
	 *   checks [run] makes while it waits log it at DEBUG, so as not to fill the log, and apply the
	 *   proxy only when it changed.
	 * @return the resolved refresh interval in milliseconds.
	 */
	private suspend fun prime(announce: Boolean = true): Long {
		val appConfig = configRepository.getCurrentConfig()
		val intervalHours = appConfig.global.trustedListRefreshIntervalHours.coerceAtLeast(MIN_INTERVAL_HOURS)
		val intervalMillis = intervalHours.hours.inWholeMilliseconds
		factory.configureTrustedListRefreshInterval(intervalMillis)
		val proxy = appConfig.global.proxy
		if (announce || proxy != appliedProxy.get()) {
			factory.configureProxy(proxy)
			appliedProxy.set(proxy)
		}

		val (useEuLotl, customTls) = collectDistinctSources(appConfig)
		val warming = "Warming trusted lists (EU LOTL=$useEuLotl, ${customTls.size} custom), " +
				"refresh every ${intervalHours}h"
		if (announce) logger.info { warming } else logger.debug { warming }
		factory.warmUpTrustedSources(useEuLotl, customTls)
		return intervalMillis
	}

	/**
	 * [prime] again, as [run] does while it waits for the next refresh. A check that fails, as when
	 * a trusted source cannot be warmed up, is logged in one WARN line, with its stack trace at
	 * DEBUG, and leaves the cycle on [configuredInterval] instead of ending it, so the scheduled
	 * refreshes go on and the next check tries again.
	 *
	 * @param configuredInterval The refresh interval the cycle runs on, in milliseconds.
	 * @return the refresh interval the configuration now sets, in milliseconds, or
	 *   [configuredInterval] when the check failed.
	 */
	private suspend fun primeAgain(configuredInterval: Long): Long =
		try {
			prime(announce = false)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			logger.warn { "Checking the trusted-list configuration failed; the refresh cycle goes on: $e" }
			logger.debug(e) { "Stack trace of the failed trusted-list configuration check" }
			configuredInterval
		}

	/**
	 * Resolve the no-profile context and every named profile, returning whether
	 * any resolved context uses the EU LOTL and the union of all custom trusted
	 * lists across them. Profiles that fail to resolve are skipped — a broken
	 * profile must not abort warmup for the rest.
	 *
	 * The registry deduplicates custom lists by identity, so returning the raw
	 * union (possibly with repeats) is intentional and harmless.
	 */
	private fun collectDistinctSources(
		appConfig: AppConfig,
	): Pair<Boolean, List<CustomTrustedListConfig>> {
		val contexts = buildList {
			add(null)
			addAll(appConfig.profiles.values)
		}
		var useEuLotl = false
		val customTls = mutableListOf<CustomTrustedListConfig>()
		for (profile in contexts) {
			val resolved = ResolvedConfig.resolve(appConfig.global, profile, operationOverrides = null)
				.getOrNull() ?: continue
			if (resolved.validation.useEuLotl != false) useEuLotl = true
			customTls += resolved.validation.customTrustedLists
		}
		return useEuLotl to customTls
	}

	private companion object {
		const val MIN_INTERVAL_HOURS = 1L

		/** Short interval between refreshes while a source is failing to load, so a reconnect recovers fast. */
		const val RETRY_INTERVAL_MS = 5L * 60L * 1000L

		/** Consecutive fast retries after which a still-failing source falls back to the normal cadence. */
		const val MAX_FAST_RETRIES = 6

		/** Longest wait between two readings of the configuration while the cycle waits for a refresh. */
		const val CONFIGURATION_CHECK_INTERVAL_MS = 5L * 60L * 1000L
	}
}
