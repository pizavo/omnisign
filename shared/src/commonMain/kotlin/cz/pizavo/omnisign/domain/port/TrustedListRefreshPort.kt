package cz.pizavo.omnisign.domain.port

import cz.pizavo.omnisign.domain.model.config.TrustedSourceId
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * Multiplatform seam over the JVM trusted-list registry, exposing just what the
 * desktop ViewModels need to drive refresh UX.
 *
 * Mirrors how `TokenService.discoveryRunning` exposes the PKCS#11 discovery
 * signal to `commonMain` without leaking the JVM/DSS layer. On targets without a
 * DSS backend (web) no implementation is bound; consumers must treat the port as
 * optional and behave as if nothing is ever refreshing.
 */
interface TrustedListRefreshPort {

	/**
	 * The set of trusted-source identities whose retained job is currently being
	 * acquired or refreshed (scheduled cycle, manual refresh, or first lazy load).
	 * Empty when idle. Scoped so a consumer can wait only for the ids it needs.
	 */
	val running: StateFlow<Set<TrustedSourceId>>

	/**
	 * Live progress of loading the trusted lists (the EU LOTL's member-state lists and any custom
	 * lists) for the in-flight refresh. [TrustedListLoadProgress.total] is `0` (render indeterminate)
	 * until the lists are scheduled; it then counts them to completion, resetting to zero between
	 * refreshes. Always `TrustedListLoadProgress()` on targets without a DSS backend.
	 */
	val trustedListLoadProgress: StateFlow<TrustedListLoadProgress>

	/**
	 * When a refresh last downloaded a trusted source's list, from its address or a cached
	 * copy younger than the refresh interval, leaving the source with trust, or `null` if no
	 * refresh has done so yet this process. Drives the "Last refreshed" label.
	 */
	val lastRefreshAt: StateFlow<Instant?>

	/**
	 * The most recent trusted-list refresh that could not refresh a source, or `null` if none
	 * has failed this process: one whose list could not be downloaded, as offline, even when an
	 * older copy still supplies its trust, or one left without trust. A fresh non-null value is
	 * the desktop's cue to notify the user: the [TrustedListRefreshFailure] subtype picks the
	 * message and names the custom lists that failed. Always `null` on targets without a DSS
	 * backend (web).
	 */
	val lastFailure: StateFlow<TrustedListRefreshFailure?>

	/**
	 * The hosts of the trusted lists that the last refresh of their source could not download though
	 * it refreshed the source, such as member-state lists of an EU LOTL it downloaded, or empty when
	 * there are none. Each goes on supplying the trust of its last downloaded copy, if there is one.
	 * Unlike [lastFailure], these lists are no cue to notify the user: the desktop names them in
	 * Settings, and the CLI's `config tl refresh` warns about them. A refresh that cannot refresh a
	 * source leaves its lists as they were, as it leaves [lastRefreshAt]. Always empty on targets
	 * without a DSS backend (web).
	 */
	val undownloadedLists: StateFlow<List<String>>

	/**
	 * The warnings about the trusted lists that the last refresh of their source downloaded but could not
	 * use though it refreshed the source, such as member-state lists of the EU LOTL whose signature could
	 * not be verified or whose content is no trusted list, or empty when there are none. Each warning gives
	 * one reason and names the lists it holds for, which supply no trust until a refresh can use them.
	 * Shown where [undownloadedLists] are, and as little a cue to notify the user. Always empty on targets
	 * without a DSS backend (web).
	 */
	val unusableLists: StateFlow<List<LocalizableText>>

	/**
	 * Trigger an immediate online refresh of every retained trusted source and
	 * suspend until it completes. Safe to call repeatedly; concurrent callers
	 * coalesce on the registry's per-entry locks.
	 *
	 * The outcome is also published through [lastRefreshAt], [lastFailure], [undownloadedLists] and
	 * [unusableLists], which may combine it with another refresh running at the same time; the returned
	 * value covers this refresh alone.
	 *
	 * @return The sources this refresh could not refresh, or `null` when it refreshed every one
	 *   of them.
	 * @throws Exception when the refresh cannot run at all, such as when a custom list's signing
	 *   certificate cannot be read.
	 */
	suspend fun refreshNow(): TrustedListRefreshFailure?
}
