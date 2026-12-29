package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedSourceId
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.model.trust.UnrefreshedTrustedList
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.commons.FileCacheDataLoader
import eu.europa.esig.dss.spi.client.http.IgnoreDataLoader
import eu.europa.esig.dss.spi.client.http.Protocol
import eu.europa.esig.dss.spi.tsl.TrustedListsCertificateSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CertificateSource
import eu.europa.esig.dss.tsl.job.TLValidationJob
import eu.europa.esig.dss.tsl.source.LOTLSource
import eu.europa.esig.dss.tsl.source.TLSource
import eu.europa.esig.dss.tsl.sync.ExpirationAndSignatureCheckStrategy
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Clock

private val logger = KotlinLogging.logger {}

/**
 * Process-wide registry of retained, identity-keyed DSS trusted-list sources.
 *
 * One retained [TLValidationJob] per distinct [TrustedSourceId] (one shared EU
 * LOTL, one per custom list). Retaining the job is the core optimization: DSS
 * keys its parse/validation cache by URL inside the job, so a re-refresh skips
 * re-parsing and re-verifying any list whose downloaded bytes are unchanged.
 * For the same reason, a job that leaves its source without certificates is not
 * kept, and the job of a hard refresh that downloaded a list replaces the
 * retained one (see [retainUnlessEmpty] and [forceRefreshAll]). An entry is kept
 * until a warm-up finds that the configuration no longer uses it (see [warmUp]).
 *
 * Locking is **per entry**, not registry-wide: each [RetainedTl] has its own
 * lock, and acquisition/refresh of one source never blocks a validation that
 * needs a different source. This is what makes the validation panel's scoped
 * wait truthful — it contends only on the ids its config needs. The trade-off
 * is that a refresh cycle updates entries sequentially, so a validation running
 * mid-cycle may observe one entry refreshed and another not yet; the cadence is
 * still a single shared interval (no per-source TTL drift).
 *
 * Every acquire/refresh is bracketed with [TrustedListRefreshSignal] begin/end
 * for its id so consumers can scope their wait precisely. A source a refresh could not refresh is
 * reported to the signal as failed; the lists a refreshed source points to that the refresh could
 * not download, such as a member-state list of the EU LOTL, are reported as not downloaded instead
 * ([TrustedListRefreshSignal.undownloadedLists]), and go on supplying the trust of their last
 * downloaded copies. Those it downloaded but could not use are reported with the reason
 * ([TrustedListRefreshSignal.unusableLists]).
 *
 * A list supplies trust only while its signature verifies against the certificates that vouch
 * for it (see [RetainedTl.synchronizationStrategy]). One that does not, for instance because it
 * was changed after it was signed, is left out and named in the warnings of the operations that
 * use its source.
 *
 * @param signal Where acquisitions and refreshes are reported.
 * @param cacheDirectory The directory downloaded lists are cached in, [DssServiceFactory.tlCacheDir]
 *   unless a test needs a cache of its own.
 * @param fetchTimeoutMillis How long a list's download may wait to connect and for each part of
 *   the answer, [DssServiceFactory.TL_FETCH_TIMEOUT_MS] unless a test needs a shorter wait.
 * @param euLotlLists Points a job of the EU LOTL's source at the lists it loads: the EU LOTL,
 *   verified against the bundled Official Journal certificates, and the lists it points to
 *   ([pointAtEuLotl]), unless a test needs lists of its own.
 * @property proxyLoginGuard Withholds a login the proxy has refused, from the lists' downloads and, as
 *   [DssServiceFactory] takes it from here, from every other loader.
 */
class TrustedSourceRegistry(
	private val signal: TrustedListRefreshSignal = TrustedListRefreshSignal(),
	private val cacheDirectory: () -> File = { DssServiceFactory.tlCacheDir() },
	private val fetchTimeoutMillis: Int = DssServiceFactory.TL_FETCH_TIMEOUT_MS,
	private val euLotlLists: (TLValidationJob) -> Unit = ::pointAtEuLotl,
	internal val proxyLoginGuard: ProxyLoginGuard = ProxyLoginGuard(),
) {

	/**
	 * A retained trusted-list source: the stable [TrustedListsCertificateSource] its jobs
	 * populate, its own lock, the most recent loading warnings, [buildJob] — the factory that
	 * builds a job over the source, both the long-lived retained [job] (whose cache makes
	 * scheduled re-refreshes cheap) and the *fresh* job (empty cache) of a user-initiated hard
	 * refresh, which must genuinely re-download and re-parse and is retained after it if it
	 * downloaded a list — [displayName], the source's human-readable name for user-facing
	 * failure notifications (`null` for the EU LOTL), and [signingCertPath], the file holding a
	 * custom list's signing certificate (`null` for the EU LOTL, whose signing certificates are
	 * bundled, and for a custom list configured without one).
	 *
	 * The registry reads [signingCertPath] itself and hands the certificate to [buildJob] (see
	 * [buildJobFor]), so [job] stays `null` while the file cannot be read. [failureReason] then says so,
	 * as it says of any other refresh that failed why it did.
	 */
	private class RetainedTl(
		val id: TrustedSourceId,
		val source: TrustedListsCertificateSource,
		val buildJob: (TrustedListsCertificateSource, FileCacheDataLoader, CertificateSource?) -> TLValidationJob,
		val displayName: String?,
		val signingCertPath: String?,
	) {
		val lock = ReentrantLock()

		/**
		 * How a log line names this source: a custom list by its [displayName] and its address, which
		 * [shownUrl] shows without the credentials it may hold.
		 */
		val label: String = when (id) {
			is TrustedSourceId.EuLotl -> "the EU LOTL"
			is TrustedSourceId.CustomList -> "'$displayName' (${shownUrl(id.url)})"
		}

		/**
		 * Decides which of this source's lists supply trust, for every job built for it.
		 *
		 * A list whose signature could not be verified is left out: the EU LOTL, verified against
		 * the bundled Official Journal certificates, the member-state lists it points to, verified
		 * against the certificates it gives for each, and a custom list configured with a signing
		 * certificate. Such a list supplies no trust even when an earlier version of it did. A
		 * custom list configured without a signing certificate cannot be verified, so it is used
		 * whatever its signature. Expired lists are used either way, so that a list its operator is
		 * late to reissue still vouches for the services it names.
		 */
		val synchronizationStrategy = ExpirationAndSignatureCheckStrategy().apply {
			setAcceptInvalidTrustedList(id is TrustedSourceId.CustomList && signingCertPath == null)
			setAcceptInvalidListOfTrustedLists(false)
			setAcceptExpiredTrustedList(true)
			setAcceptExpiredListOfTrustedLists(true)
		}

		/**
		 * Whether this source's list is read from the local file system rather than downloaded: a
		 * custom list at an address that names no network protocol
		 * ([TrustedSourceRegistry.isLocalAddress]), such as the `file:` URL a list compiled by the
		 * trusted-list builder is registered at. Its online loader reads the file again whenever
		 * the list is loaded or refreshed (see [newOnlineLoader]).
		 */
		val readsLocalFile: Boolean = id is TrustedSourceId.CustomList && isLocalAddress(id.url)

		@Volatile
		var job: TLValidationJob? = null

		@Volatile
		var initialized = false

		@Volatile
		var warnings: List<LocalizableText> = emptyList()

		/**
		 * Whether this source's last refresh could not download one of its lists, so whatever
		 * trust that list gives comes from an older copy, the cached one or an earlier
		 * refresh's: [warnings] then hold [MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE],
		 * which names such lists.
		 */
		val refreshIncomplete: Boolean
			get() = warnings.any {
				(it as? LocalizableText.Keyed)?.key == MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE
			}

		/**
		 * The hosts of the lists this source's last refresh could not download, those
		 * [MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE] names in [warnings], whatever the
		 * refresh's outcome (see [recordWarnings]).
		 */
		@Volatile
		var undownloadedHosts: List<String> = emptyList()

		/**
		 * The [undownloadedHosts] of the last refresh that refreshed this source (see [recordRefreshed]):
		 * the lists it could not download though it downloaded the source's list, such as member-state
		 * lists of the EU LOTL. A refresh that cannot refresh the source leaves them as they are, as it
		 * leaves the time of the last refresh, since the source is then reported as failed instead.
		 */
		@Volatile
		var undownloadedWhenRefreshed: List<String> = emptyList()

		/**
		 * Why the last attempt to load or refresh this source failed, for the log and the CLI, as
		 * [recordWarnings] or [recordUnreadableSigningCertificate] noted it. `null` when the source's list was
		 * downloaded, verified and read, even if it supplied no certificate.
		 */
		@Volatile
		var failureReason: String? = null

		/**
		 * The warnings of the last refresh that refreshed this source about lists that supply no trust (see
		 * [recordRefreshed]), which the source reports, and which keep each of them from being logged at WARN
		 * at every refresh.
		 */
		@Volatile
		var unusableWarnings: List<LocalizableText> = emptyList()
	}

	/**
	 * Re-download threshold for the online [FileCacheDataLoader], in milliseconds.
	 * Defaults to [DssServiceFactory.TL_CACHE_EXPIRATION_MS]; the refresh scheduler
	 * sets it from the process-global `trustedListRefreshIntervalHours` setting, and a
	 * new value applies from the next load or refresh of each source (see [retainedJob]). A list
	 * kept in a local file is read again whatever the age of its copy (see [newOnlineLoader]).
	 */
	@Volatile
	var cacheExpirationMillis: Long = DssServiceFactory.TL_CACHE_EXPIRATION_MS

	/**
	 * The proxy the configuration sets for the downloads of the lists, or `null` for the one the
	 * JVM's proxy selector names. [DssServiceFactory.configureProxy] sets it, and a new value applies
	 * from the next load or refresh of each source, as a new [cacheExpirationMillis] does.
	 */
	@Volatile
	var proxyConfig: ProxyConfig? = null

	private val entries = ConcurrentHashMap<TrustedSourceId, RetainedTl>()

	/**
	 * Creates the [executor] on first use; [shutdown] asks it whether it has.
	 */
	private val lazyExecutor: Lazy<ExecutorService> = lazy {
		val poolSize = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
		Executors.newFixedThreadPool(poolSize) { runnable ->
			Thread(runnable, "omnisign-tl-refresh").apply { isDaemon = true }
		}
	}

	/**
	 * Shared, bounded, daemon-threaded executor for every retained job, capping
	 * the peak thread/CPU spike of the unavoidable changed-content refresh.
	 * Lazily created so configs/tests that build no job never allocate it.
	 */
	private val executor: ExecutorService by lazyExecutor

	/**
	 * Counting wrapper over [executor] shared by every retained job (EU LOTL and custom lists), so
	 * the desktop can show a determinate "loaded of N" bar covering all trusted lists fetched in a
	 * refresh. It delegates execution to the shared pool (no extra threads) and reports per-list
	 * task progress to [signal]; its counters span a whole refresh via [withProgressSession].
	 */
	private val countingExecutor: CountingExecutorService by lazy {
		CountingExecutorService(executor) { submitted, completed ->
			signal.reportTrustedListProgress(loaded = completed, total = submitted)
		}
	}

	/**
	 * Depth of in-flight refresh operations sharing one progress reading. The outermost operation
	 * zeroes the counters and the last to finish clears them, so a whole cycle accumulates into a
	 * single cumulative bar instead of resetting per source.
	 */
	private val progressSessionDepth = java.util.concurrent.atomic.AtomicInteger(0)

	/**
	 * Failures accumulated during the current refresh session, flushed as one aggregate
	 * [TrustedListRefreshFailure] when the outermost session ends — so a whole cycle (startup
	 * warmup or a refresh) yields a single notification rather than one per failed source.
	 * [sessionLotlReason] is why the EU LOTL failed, if it did (prioritised on flush);
	 * [sessionFailedCustomLists] collects the custom lists that failed. Both are thread-safe because
	 * concurrent operations share one process-global session.
	 */
	private val sessionLotlReason = AtomicReference<String?>(null)
	private val sessionFailedCustomLists = java.util.concurrent.ConcurrentLinkedQueue<UnrefreshedTrustedList>()

	/**
	 * Run [block] as one progress session: zero the shared [countingExecutor] counters and the
	 * failure accumulator when the outermost session starts, and when it ends clear the published
	 * progress, publish the lists the retained sources' last refreshes could not download or not use
	 * though they refreshed the sources ([RetainedTl.undownloadedWhenRefreshed],
	 * [RetainedTl.unusableWarnings]), and flush any accumulated failures as a single aggregate
	 * [TrustedListRefreshFailure] — so the progress count spans every source the refresh touches and
	 * failures collapse to one notification (EU LOTL prioritised).
	 */
	private fun <T> withProgressSession(block: () -> T): T {
		if (progressSessionDepth.getAndIncrement() == 0) {
			countingExecutor.reset()
			sessionLotlReason.set(null)
			sessionFailedCustomLists.clear()
		}
		try {
			return block()
		} finally {
			if (progressSessionDepth.decrementAndGet() == 0) {
				signal.resetTrustedListProgress()
				signal.reportUndownloadedLists(entries.values.flatMap { it.undownloadedWhenRefreshed }.distinct())
				signal.reportUnusableLists(entries.values.flatMap { it.unusableWarnings }.distinct())
				TrustedListRefreshFailure.of(
					lotlReason = sessionLotlReason.get(),
					failedCustomLists = sessionFailedCustomLists.toList(),
					at = Clock.System.now(),
				)?.let { signal.reportFailure(it) }
			}
		}
	}

	/**
	 * Record, within the current refresh session, that [entry] failed to load, and log why in one line:
	 * [RetainedTl.failureReason], or that it supplied no certificate when the source has no other. Flushed as
	 * one aggregate by [withProgressSession].
	 *
	 * The line is logged at WARN, so once for each refresh that fails, or at DEBUG [beforeHardRefresh]: the
	 * hard refresh that follows the warm-up logs why the source fails then, so that neither the log nor
	 * `config tl refresh` says it twice.
	 *
	 * @return The reason.
	 */
	private fun accumulateFailure(entry: RetainedTl, beforeHardRefresh: Boolean = false): String {
		val reason = entry.failureReason ?: "it supplied no certificate"
		val message = "Could not refresh ${entry.label}: $reason"
		if (beforeHardRefresh) logger.debug { message } else logger.warn { message }
		if (entry.displayName == null) sessionLotlReason.set(reason)
		else sessionFailedCustomLists.add(UnrefreshedTrustedList(entry.displayName, reason))
		return reason
	}

	/**
	 * Record that the refresh just run refreshed [entry]: the lists it could not download, which
	 * [recordWarnings] noted, become those the source reports, until another refresh refreshes it.
	 * A member-state list the EU LOTL points to that could not be downloaded is reported so, as one
	 * not refreshed, rather than as a failure of its source, which would notify the user.
	 *
	 * The warnings about those of its lists that were downloaded but supply no trust, because their signature
	 * could not be verified or their content could not be read as a trusted list, become those the source
	 * reports in the same way. Each is logged, too, at WARN when it is new and at DEBUG while it stays the
	 * same or when the refresh was [askedFor]: whoever asks for a refresh is shown what it reports, on the
	 * terminal by `config tl refresh`, where the log line would only repeat it.
	 *
	 * @param askedFor Whether the refresh is a manual hard refresh or the warm-up before one.
	 */
	private fun recordRefreshed(entry: RetainedTl, askedFor: Boolean = false) {
		entry.undownloadedWhenRefreshed = entry.undownloadedHosts
		val unusable = entry.warnings.filter { (it as? LocalizableText.Keyed)?.key in UNUSABLE_LIST_KEYS }
		unusable.forEach { warning ->
			if (askedFor || warning in entry.unusableWarnings) logger.debug { warning.english() }
			else logger.warn { warning.english() }
		}
		entry.unusableWarnings = unusable
	}

	/**
	 * Select the trusted sources [config] requires (the EU LOTL and its custom lists), acquiring
	 * (and lazily warming) each one, and wire them — together with the directly-trusted
	 * [directAnchors] resolved from the app-managed trust store — into [cv] as a single aggregated
	 * trusted-cert source.
	 *
	 * A source that could not be loaded, such as a custom list whose signing certificate cannot
	 * be read, is wired in empty and adds the warning that says why, so the operation goes on
	 * with the other sources.
	 *
	 * @param directAnchors Directly-trusted certificates (from the trust store) to aggregate
	 *   alongside the trusted lists; empty when the active scope trusts no direct anchors.
	 * @return the union of loading warnings for the sources this config uses, so a
	 *   profile is never shown warnings about another profile's lists.
	 */
	fun composeInto(
		cv: CommonCertificateVerifier,
		config: ResolvedConfig,
		directAnchors: List<ResolvedTrustAnchor> = emptyList(),
	): List<LocalizableText> = withProgressSession {
		val validation = config.validation
		val sources = mutableListOf<CertificateSource>()
		val warnings = mutableListOf<LocalizableText>()

		if (validation.useEuLotl != false) {
			val entry = acquireLotl()
			sources += entry.source
			warnings += entry.warnings
		}

		for (tl in validation.customTrustedLists) {
			val entry = acquireCustom(tl)
			sources += entry.source
			warnings += entry.warnings
		}

		DssServiceFactory.buildTrustedCertSource(directAnchors)
			?.let { sources += it }

		if (sources.isNotEmpty()) {
			cv.setTrustedCertSources(*sources.toTypedArray())
		}
		warnings
	}

	/**
	 * Ensure the entries for [useEuLotl] and [customTls] exist and are loaded, and let go of
	 * every other entry.
	 * Used by the startup warmup so the first validation hits warm sources, and
	 * before every manual hard refresh so that refresh covers every configured list.
	 *
	 * [useEuLotl] and [customTls] stand for every source the configuration uses, its profiles'
	 * included, so any other entry belongs to a list taken out of the configuration or given
	 * another address or signing certificate, or to the EU LOTL once nothing uses it. Such an
	 * entry is let go of, so that the refreshes neither download it nor report it as failed, and
	 * an empty one no longer makes the scheduler retry soon (see [hasIncompleteTrust]). An entry
	 * that is still used is kept as it is, without being loaded again.
	 *
	 * @param beforeHardRefresh Whether [forceRefreshAll] follows, which then logs why a source fails and
	 *   reports the lists it could not use.
	 */
	fun warmUp(
		useEuLotl: Boolean,
		customTls: List<CustomTrustedListConfig>,
		beforeHardRefresh: Boolean = false,
	) = withProgressSession {
		val configured = buildSet {
			if (useEuLotl) add(TrustedSourceId.EuLotl)
			customTls.forEach { add(customListId(it)) }
		}
		val unused = entries.filterKeys { it !in configured }
		if (unused.isNotEmpty()) {
			entries.keys.removeAll(unused.keys)
			val labels = unused.values.joinToString { it.label }
			logger.info { "Let go of ${unused.size} trusted source(s) the configuration no longer uses: $labels" }
		}
		if (useEuLotl) acquireLotl(beforeHardRefresh)
		customTls.forEach { acquireCustom(it, beforeHardRefresh) }
	}

	/**
	 * Online-refresh every retained source on the global refresh cycle. Each
	 * entry is refreshed under its own lock and bracketed with the refresh
	 * signal, so a validation needing a different source is not blocked.
	 *
	 * The cycle's outcome is recorded on the signal: each source the cycle could not refresh is
	 * accumulated, one whose list could not be downloaded, whether its download failed or threw,
	 * though it goes on serving the trust an older copy gave, and one left without trust, such as a
	 * custom list whose new version cannot be verified; they are flushed as one aggregate failure
	 * when the session ends, and a fresh "Last refreshed" timestamp is stamped when at least one
	 * source refreshed — both when the cycle is mixed. A source counts as refreshed when the cycle
	 * downloaded its list, the EU LOTL or the custom list, and it holds trust (see [refreshOnline]);
	 * the lists it points to that the cycle could not download or not use are then recorded (see
	 * [recordRefreshed]).
	 *
	 * A source that has no retained job, because its signing certificate could not be
	 * read or its last job left it without certificates (see [retainUnlessEmpty]), gets
	 * one built first, so a restored or corrected certificate file is picked up by the
	 * next cycle; while the file still cannot be read, the source is accumulated as failed.
	 */
	fun refreshAll() = withProgressSession {
		var loadedAny = false
		entries.values.forEach { entry ->
			entry.lock.withLock {
				signal.begin(entry.id)
				try {
					val job = retainedJob(entry)
					val downloaded = job != null && refreshOnline(entry, job)
					job?.let { retainUnlessEmpty(entry, it) }
					if (downloaded && entry.source.certificates.isNotEmpty()) {
						loadedAny = true
						recordRefreshed(entry)
					} else {
						accumulateFailure(entry)
					}
				} finally {
					signal.end(entry.id)
				}
			}
		}
		if (loadedAny) signal.markRefreshed(Clock.System.now())
	}

	/**
	 * Hard-refresh every retained source.
	 *
	 * Backs the user-initiated "Refresh now" (desktop) and `config tl refresh`
	 * (CLI). Unlike the cache-gated scheduled [refreshAll], this builds a **fresh**
	 * [TLValidationJob] per entry with an expiration-zero online loader. A fresh
	 * job has an empty in-memory cache, so DSS cannot short-circuit on unchanged
	 * digests — it is forced to actually re-download, re-parse and re-verify every
	 * list, then synchronize the result into the entry's stable source. Genuinely
	 * heavy by design; that is what the user asked for.
	 *
	 * DSS rebuilds the source from the lists the job parsed, so a list the fresh job
	 * could not download, while it downloaded others, would drop out of the source with
	 * the trust it supplied, though the warnings say an older copy still supplies it.
	 * Such lists are therefore loaded from their cached copies afterwards
	 * ([loadUndownloadedFromCache]), as a start loads them.
	 *
	 * When its refresh completed and downloaded the source's list, the fresh job then
	 * becomes the retained one, with a cache-gated loader again, because the source now
	 * holds what it loaded. The old job never saw the copies this refresh
	 * downloaded, and DSS updates the source only when a job parses a list again,
	 * so under the old job a list this refresh could not download or verify would
	 * stay out of the source even after its URL served the copy the old job had
	 * loaded, until its operator published a new version. Like any other, the
	 * fresh job is not kept when it left the source without certificates (see
	 * [retainUnlessEmpty]).
	 *
	 * A fresh job that could not download the source's list parsed none, so it left the
	 * source as it was, and the old job is kept. Its cache still holds every list it loaded, so
	 * it goes on serving a list whose download fails in a later cycle, which the
	 * fresh job, having parsed none, would drop as soon as another list made it
	 * update the source. The old job is kept, too, when the refresh threw.
	 *
	 * The outcome is recorded on the signal as [refreshAll] records it, the lists a refreshed source
	 * points to that could not be downloaded or not used included, and the failures are also
	 * returned, because the session flush may merge them with the failures of an
	 * operation running at the same time. A source whose signing certificate cannot
	 * be read gets no fresh job and is among the failed ones; the others are still
	 * refreshed. A source that loaded earlier keeps serving its last good trust when
	 * its download fails, but not when the list it downloads cannot be verified; either
	 * way it is among the failed ones.
	 *
	 * @return The sources this refresh could not refresh, each with the reason, or `null` when it
	 *   refreshed every one of them or none is retained.
	 */
	fun forceRefreshAll(): TrustedListRefreshFailure? = withProgressSession {
		logger.info { "Hard refresh: ${entries.size} retained trusted source(s) to re-download" }
		var loadedAny = false
		var lotlReason: String? = null
		val failedCustomLists = mutableListOf<UnrefreshedTrustedList>()
		entries.values.forEach { entry ->
			entry.lock.withLock {
				signal.begin(entry.id)
				try {
					logger.info { "Hard-refreshing ${entry.label} (fresh job, forced network re-download)" }
					val freshJob = buildJobFor(entry) {
						newOnlineLoader(entry).apply { setCacheExpirationTime(FORCE_REFRESH_EXPIRATION_MS) }
					}
					val downloaded = freshJob != null && refreshOnline(entry, freshJob)
					if (downloaded && freshJob != null) {
						if (entry.refreshIncomplete) loadUndownloadedFromCache(entry, freshJob)
						freshJob.setOnlineDataLoader(newOnlineLoader(entry))
						retainUnlessEmpty(entry, freshJob)
					}
					if (downloaded && entry.source.certificates.isNotEmpty()) {
						loadedAny = true
						recordRefreshed(entry, askedFor = true)
					} else {
						val reason = accumulateFailure(entry)
						if (entry.displayName == null) lotlReason = reason
						else failedCustomLists += UnrefreshedTrustedList(entry.displayName, reason)
					}
				} finally {
					signal.end(entry.id)
				}
			}
		}
		val now = Clock.System.now()
		if (loadedAny) signal.markRefreshed(now)
		TrustedListRefreshFailure.of(lotlReason, failedCustomLists, at = now)
	}

	/**
	 * Whether any retained trusted source finished loading but holds no certificates —
	 * i.e. it failed to obtain trust (a cold cache while offline, an unreachable
	 * source URL, a signing certificate that cannot be read, or a list whose signature
	 * could not be verified) — or its last refresh could not download one of its lists,
	 * so it goes on with an older copy (see [RetainedTl.refreshIncomplete]), as after a
	 * start offline on a cache older than the refresh interval. The refresh scheduler
	 * polls this to retry soon after a failure instead of waiting a full cycle.
	 * `false` when every retained source has trust and downloaded each of its lists, or
	 * none is retained.
	 */
	fun hasIncompleteTrust(): Boolean =
		entries.values.any { it.initialized && (it.source.certificates.isEmpty() || it.refreshIncomplete) }

	/**
	 * Whether the shared EU LOTL source is retained and currently holds trust. `false` when the
	 * LOTL was never acquired, or when it failed to load (a cold cache while offline). Lets the
	 * validation layer tell "no EU trust data at all" apart from "this certificate simply isn't on
	 * the LOTL", so it warns about a failed LOTL download only when EU trust is genuinely missing.
	 */
	fun euLotlTrustLoaded(): Boolean =
		entries[TrustedSourceId.EuLotl]?.source?.certificates?.isNotEmpty() == true

	/**
	 * Shut the shared executor down, if it was ever created, even when every entry that used it
	 * has since been let go of (see [warmUp]). Invoked when a long-running host stops; a
	 * one-shot CLI relies on the daemon threads instead and need not call this.
	 */
	fun shutdown() {
		if (lazyExecutor.isInitialized()) executor.shutdownNow()
	}

	/** Acquire the shared EU LOTL entry, building + offline-first warming once, as [acquire] does. */
	private fun acquireLotl(beforeHardRefresh: Boolean = false): RetainedTl =
		acquire(
			TrustedSourceId.EuLotl,
			displayName = null,
			signingCertPath = null,
			beforeHardRefresh = beforeHardRefresh,
		) { source, onlineLoader, _ ->
			newJob(source, onlineLoader, countingExecutor).apply(euLotlLists)
		}

	/** The identity the entry of the custom trusted list [config] is retained by. */
	private fun customListId(config: CustomTrustedListConfig): TrustedSourceId =
		TrustedSourceId.CustomList(config.source, config.signingCertPath)

	/**
	 * Acquire the retained entry for a custom trusted list by its identity. A list without a name is
	 * called by its source as [shownUrl] shows it, because the name ends in warnings that the server
	 * sends to its clients.
	 */
	private fun acquireCustom(config: CustomTrustedListConfig, beforeHardRefresh: Boolean = false): RetainedTl =
		acquire(
			customListId(config),
			displayName = config.name.ifBlank { shownUrl(config.source) },
			signingCertPath = config.signingCertPath,
			beforeHardRefresh = beforeHardRefresh,
		) { source, onlineLoader, signingCertificate ->
			newJob(source, onlineLoader, countingExecutor).apply {
				setTrustedListSources(
					TLSource().apply {
						url = config.source
						signingCertificate?.let { certificateSource = it }
					}
				)
			}
		}

	/**
	 * Get-or-create the retained entry for [id]. The cheap shell (the source, with no
	 * job and no I/O) is created atomically per id; building the job and the slow
	 * offline-first warm run once under the entry's own lock, bracketed with the
	 * refresh signal so the first lazy load is visible to scoped waiters.
	 *
	 * The one-time warm records its outcome —
	 * [markRefreshed][TrustedListRefreshSignal.markRefreshed] on the signal and [recordRefreshed] when it
	 * refreshed the source (see [refreshOfflineFirst]), or [accumulateFailure] when it
	 * did not (a list that could not be downloaded, whose trust then comes from an older
	 * cached copy if there is one, a signing certificate that cannot be read, or a list
	 * whose signature could not be verified) so the session flush
	 * notifies the user — keeping the "Last refreshed" indicator honest instead of
	 * silently degrading to an empty or outdated trust store. The entry is still marked
	 * [initialized][RetainedTl.initialized] on failure: re-attempting on every
	 * subsequent validation would stall each one up to the fetch timeout while
	 * offline; recovery is via the scheduled cycle or a manual refresh.
	 * [beforeHardRefresh] is as in [warmUp].
	 */
	private fun acquire(
		id: TrustedSourceId,
		displayName: String?,
		signingCertPath: String?,
		beforeHardRefresh: Boolean,
		buildJob: (TrustedListsCertificateSource, FileCacheDataLoader, CertificateSource?) -> TLValidationJob,
	): RetainedTl {
		entries[id]?.let { if (it.initialized) return it }
		val entry = entries.computeIfAbsent(id) { key ->
			RetainedTl(key, TrustedListsCertificateSource(), buildJob, displayName, signingCertPath)
		}
		entry.lock.withLock {
			if (!entry.initialized) {
				signal.begin(id)
				val loaded = try {
					refreshOfflineFirst(entry)
				} finally {
					signal.end(id)
				}
				entry.initialized = true
				if (loaded) {
					signal.markRefreshed(Clock.System.now())
					recordRefreshed(entry, askedFor = beforeHardRefresh)
				} else {
					accumulateFailure(entry, beforeHardRefresh)
				}
			}
		}
		return entry
	}

	/**
	 * The retained job of [entry], built over a cache-gated online loader on first use and
	 * again after a refresh dropped it (see [retainUnlessEmpty]). A job already retained is
	 * handed a new such loader each time, so that it downloads again the copies older than the
	 * [cacheExpirationMillis] a changed refresh interval has set since, not the one it was built
	 * under. `null` while the entry's signing certificate cannot be read; each call tries again,
	 * so a restored file is picked up by the next refresh.
	 */
	private fun retainedJob(entry: RetainedTl): TLValidationJob? =
		entry.job?.apply { setOnlineDataLoader(newOnlineLoader(entry)) }
			?: buildJobFor(entry) { newOnlineLoader(entry) }?.also { entry.job = it }

	/**
	 * Build a job for [entry] over the loader [onlineLoader] creates, after reading the
	 * entry's signing certificate from [RetainedTl.signingCertPath]. The job leaves out a list
	 * whose signature could not be verified, as [RetainedTl.synchronizationStrategy] decides.
	 *
	 * No job is built when the certificate cannot be read — the file is missing or
	 * unreadable, or holds no certificate — because a list must never be loaded without
	 * the certificate configured to verify its signature; [recordUnreadableSigningCertificate]
	 * says why instead. [onlineLoader] is only called once the certificate has been read, so a
	 * list that cannot be loaded does not touch the cache directory.
	 *
	 * @return The new job, or `null` when the signing certificate cannot be read.
	 */
	private fun buildJobFor(entry: RetainedTl, onlineLoader: () -> FileCacheDataLoader): TLValidationJob? {
		val signingCertificate = entry.signingCertPath?.let { path ->
			try {
				DssServiceFactory.buildCertSourceFromFile(path)
			} catch (e: Exception) {
				recordUnreadableSigningCertificate(entry, path, e)
				return null
			}
		}
		return entry.buildJob(entry.source, onlineLoader(), signingCertificate).apply {
			setSynchronizationStrategy(entry.synchronizationStrategy)
		}
	}

	/**
	 * Record that the signing certificate of [entry] at [path] cannot be read, for the reason
	 * [cause] gives, as why the refresh fails ([RetainedTl.failureReason]). Only custom lists have a
	 * [RetainedTl.signingCertPath], and each of them has a [RetainedTl.displayName].
	 *
	 * An entry without a retained job holds no trust from the list, so its warnings become
	 * [MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE], which reaches the
	 * report of every validation that uses the list. An entry with a retained job keeps
	 * serving the trust it loaded before, and its warnings with it.
	 */
	private fun recordUnreadableSigningCertificate(entry: RetainedTl, path: String, cause: Exception) {
		entry.failureReason =
			shownInReport("its signing certificate $path cannot be read: ${cause.message ?: cause::class.simpleName}")
		if (entry.job == null) {
			entry.warnings = listOf(
				LocalizableText.of(
					MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE,
					entry.displayName.orEmpty(),
					path,
				)
			)
		}
	}

	/**
	 * Build an online [FileCacheDataLoader] for [entry] over the persistent [cacheDirectory].
	 *
	 * It downloads a list again only when its cached copy is older than [cacheExpirationMillis],
	 * except a list kept in a local file ([RetainedTl.readsLocalFile]), which it reads again
	 * however young the copy, so that a list compiled again to the same file is used at once.
	 * Reading a local file costs next to nothing, and the copy still stands in, through the
	 * offline loader, when the file cannot be read.
	 *
	 * The loader is a [TrustedListCacheLoader], which caches nothing but trusted lists. When what a list's
	 * address or file supplies is none, or cannot be cached, a copy that is one, or that cannot be read, is
	 * kept and the refresh fails for that list, as when it cannot be downloaded; without such a copy, the next
	 * refresh asks the address again, however soon it comes.
	 *
	 * The underlying [ProxyAuthDataLoader] is given the augmented TL-transport trust
	 * ([DssServiceFactory.configureTlTransportTrust]) so member-state lists whose
	 * TLS chains anchor in national eIDAS roots absent from a trimmed `cacerts`
	 * (JetBrains Runtime on the desktop) still download; full path validation is
	 * preserved. It goes through [proxyConfig], or without one through the proxy the JVM names
	 * ([DssServiceFactory.applyProxy]). It reads a file only for a list the user keeps in one, so that no list
	 * of the EU LOTL, whose addresses come from the network, is read from this machine. A download of more than
	 * 20 MB fails, as DSS takes no more, and the copy stays in use.
	 *
	 * Used for the retained job's cache-gated loader, and, with expiration forced
	 * to zero, for the loader a [forceRefreshAll] hard refresh downloads with
	 * before its job is retained.
	 */
	private fun newOnlineLoader(entry: RetainedTl): FileCacheDataLoader {
		val cacheDir = cacheDirectory().also { it.mkdirs() }
		val proxy = proxyConfig
		return TrustedListCacheLoader(cacheDir).apply {
			setCacheExpirationTime(if (entry.readsLocalFile) FORCE_REFRESH_EXPIRATION_MS else cacheExpirationMillis)
			setDataLoader(
				ProxyAuthDataLoader(loginGuard = proxyLoginGuard).apply {
					DssServiceFactory.applyTimeout(this, fetchTimeoutMillis)
					DssServiceFactory.applyProxy(this, proxy)
					DssServiceFactory.configureTlTransportTrust(this)
					acceptedProtocols =
						if (entry.readsLocalFile) DOWNLOAD_PROTOCOLS + Protocol.FILE else DOWNLOAD_PROTOCOLS
				}
			)
		}
	}

	/**
	 * Build a retained [TLValidationJob] bound to [source] with the shared
	 * executor, an offline loader over [cacheDirectory], and the supplied [onlineLoader].
	 *
	 * The offline loader serves a cached copy however old it is and never downloads. It is
	 * given an [IgnoreDataLoader] because [FileCacheDataLoader] refuses to read even its own
	 * cache without a data loader, which would leave every offline refresh empty.
	 */
	private fun newJob(
		source: TrustedListsCertificateSource,
		onlineLoader: FileCacheDataLoader,
		executorService: ExecutorService,
	): TLValidationJob {
		val cacheDir = cacheDirectory().also { it.mkdirs() }
		return TLValidationJob().apply {
			setExecutorService(executorService)
			setTrustedListCertificateSource(source)
			setOfflineDataLoader(
				FileCacheDataLoader(IgnoreDataLoader()).apply {
					setCacheExpirationTime(DssServiceFactory.CACHE_NEVER_EXPIRE)
					setFileCacheDirectory(cacheDir)
				}
			)
			setOnlineDataLoader(onlineLoader)
		}
	}

	/**
	 * Offline-first warm: load the copies in the on-disk cache, however old, then
	 * refresh online those older than [cacheExpirationMillis], and a list kept in a local
	 * file whatever its age. The online loader serves the younger copies of downloaded
	 * lists from the cache, so a fresh cache needs no network. A list whose
	 * download fails keeps the copy the offline pass loaded, so its trust survives an
	 * outage and its warning says it could not be refreshed; a cold cache is filled by
	 * the online pass.
	 *
	 * The online pass is what keeps a one-shot CLI command, which has no refresh cycle,
	 * from going on with stale lists. A long-running host's scheduled [refreshAll]
	 * refreshes them afterwards, with this job unless it left the source without
	 * certificates (see [retainUnlessEmpty]).
	 *
	 * @return `true` when the online pass downloaded the source's list, from its address or
	 *   a cached copy younger than the refresh interval, and the source holds trust;
	 *   `false` when it could not, even though the offline pass may have loaded an older
	 *   copy, when the source holds no trust, or when no job could be built because the
	 *   signing certificate cannot be read, leaving the source empty.
	 */
	private fun refreshOfflineFirst(entry: RetainedTl): Boolean {
		val job = retainedJob(entry) ?: return false
		runCatching { job.offlineRefresh() }
			.onFailure { logger.debug(it) { "Offline TL refresh failed; trying online" } }
		val failure = runCatching { job.onlineRefresh() }
			.onFailure { logger.debug(it) { "Online TL refresh failed; trust may be incomplete" } }
			.exceptionOrNull()
		recordWarnings(entry, job, failure)
		retainUnlessEmpty(entry, job)
		return failure == null && DssServiceFactory.downloadedAnySource(job.summary) &&
				entry.source.certificates.isNotEmpty()
	}

	/**
	 * Online-refresh [job] (the retained job for the scheduled cycle, or a fresh
	 * job for a forced hard refresh), then refresh [entry]'s warnings from it.
	 * The caller decides whether to keep the job (see [retainUnlessEmpty]).
	 *
	 * DSS records a download that fails in the job's summary instead of throwing, so a
	 * refresh that completes may still have downloaded nothing, as offline; the summary
	 * tells ([DssServiceFactory.downloadedAnySource]).
	 *
	 * @return `true` when the refresh completed and downloaded the source's list, the EU
	 *   LOTL or the custom list, from its address or the cache; `false` when it could
	 *   not download it or threw, in which case the last good trust is still served.
	 */
	private fun refreshOnline(entry: RetainedTl, job: TLValidationJob): Boolean {
		var failure: Throwable? = null
		val elapsed = kotlin.system.measureTimeMillis {
			runCatching { job.onlineRefresh() }.onFailure {
				failure = it
				logger.debug(it) { "Online TL refresh of ${entry.label} failed; serving last good trust" }
			}
		}
		logger.info { "onlineRefresh of ${entry.label} took ${elapsed}ms" }
		recordWarnings(entry, job, failure)
		return failure == null && DssServiceFactory.downloadedAnySource(job.summary)
	}

	/**
	 * Load the lists that the hard refresh [job] just ran could not download from their cached
	 * copies, so that the lists it downloaded do not push them out of the source of [entry].
	 *
	 * DSS rebuilds a source from every list its job has parsed whenever one of them changes, and
	 * the fresh job of a hard refresh has parsed only the lists it downloaded. Its offline pass
	 * reads the cached copy of each list, however old: that of a list it downloaded is the copy
	 * it has just cached and parsed, which it leaves as it is, and that of a list it could not
	 * download is the copy an earlier refresh cached, which it parses and verifies, as a start
	 * does. The warnings of [entry], recorded from the download, still name the lists that could
	 * not be downloaded, so the refresh scheduler tries them again soon.
	 */
	private fun loadUndownloadedFromCache(entry: RetainedTl, job: TLValidationJob) {
		runCatching { job.offlineRefresh() }
			.onFailure { logger.warn(it) { "Loading the cached copies of the lists of ${entry.label} failed" } }
	}

	/**
	 * Keep [job] as the retained job of [entry], unless the refresh it just ran left the source
	 * without certificates. Such a job is dropped, so the next refresh builds a new one, which
	 * parses and verifies every list again.
	 *
	 * A job gives the source new certificates only when it parses a list again, which it does
	 * only when the list's downloaded copy changes. A job that left the source empty would keep
	 * it empty after the cause was gone: once a pivot list that failed to download comes through,
	 * it verifies the EU LOTL again but does not update the source, and it reads a custom list's
	 * signing certificate only when it is built, so it never sees that file corrected. Dropping
	 * such a job loses no trust. A job that left only some lists out is kept, so that it goes on
	 * serving the lists it then fails to download; those are member-state lists, which it verifies
	 * again whenever they or the EU LOTL change.
	 */
	private fun retainUnlessEmpty(entry: RetainedTl, job: TLValidationJob) {
		entry.job = job.takeIf { entry.source.certificates.isNotEmpty() }
	}

	/**
	 * Replace the warnings of [entry] with those of [job]'s last refresh, its
	 * [RetainedTl.undownloadedHosts] with the lists that refresh could not download, and its
	 * [RetainedTl.failureReason] with why the refresh failed: [failure] when it threw one, or what
	 * the summary of [job] says ([trustedListFailureReason]).
	 */
	private fun recordWarnings(entry: RetainedTl, job: TLValidationJob, failure: Throwable?) {
		val summary = job.summary
		val address = (entry.id as? TrustedSourceId.CustomList)?.url.orEmpty()
		entry.undownloadedHosts = DssServiceFactory.undownloadedListHosts(summary, entry.synchronizationStrategy)
		entry.warnings = DssServiceFactory.collectTlWarnings(summary, entry.synchronizationStrategy)
		entry.failureReason = failure?.let { "the refresh stopped with ${shownFailure(it.toString(), address)}" }
			?: trustedListFailureReason(summary, entry.synchronizationStrategy)
	}

	/** Registry constants, the lists the EU LOTL's source loads, and the addresses read from local files. */
	internal companion object {
		/** The warnings about lists that were downloaded but supply no trust. */
		private val UNUSABLE_LIST_KEYS = setOf(
			MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,
			MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,
		)

		/**
		 * Cache-expiration value that forces [FileCacheDataLoader] to treat every
		 * cached file as expired (`now - lastModified >= 0` always holds), so a
		 * hard refresh always re-downloads, and a list kept in a local file is
		 * always read again.
		 */
		private const val FORCE_REFRESH_EXPIRATION_MS = 0L

		/** The protocols a trusted list is downloaded over. */
		private val DOWNLOAD_PROTOCOLS = listOf(Protocol.HTTP, Protocol.HTTPS, Protocol.LDAP, Protocol.FTP)

		/**
		 * Whether [FileCacheDataLoader] reads the list at [address] from the local file system
		 * instead of downloading it: it downloads a list only from an HTTP(S), LDAP or FTP
		 * address, whatever the case of its scheme, and reads any other, such as a `file:` URL.
		 */
		fun isLocalAddress(address: String): Boolean {
			val normalized = address.trim().lowercase()
			return !Protocol.isHttpUrl(normalized) && !Protocol.isLdapUrl(normalized) && !Protocol.isFtpUrl(normalized)
		}

		/**
		 * Point [job] at the EU LOTL, verified against the bundled Official Journal certificates,
		 * with the pivots that carry it from one set of those certificates to the next.
		 */
		fun pointAtEuLotl(job: TLValidationJob) {
			job.setListOfTrustedListSources(
				LOTLSource().apply {
					url = DssServiceFactory.EU_LOTL_URL
					certificateSource = DssServiceFactory.buildOjCertificateSource()
					isPivotSupport = true
				}
			)
		}
	}
}
