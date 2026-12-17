package cz.pizavo.omnisign.data.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide "a PKCS#11 discovery cycle is in flight" signal, reference-counted across
 * every producer that can populate the probe cache.
 *
 * Unified across:
 * - [Pkcs11WarmupService] at application start.
 * - [Pkcs11CacheInvalidator] background rediscovery launched by a PC/SC reader-state event.
 * - Direct [Pkcs11Discoverer.discoverTokens] calls.
 *
 * Held as a single shared instance (Koin `single`) so every producer and consumer observes
 * one coherent flag.  Consumers that want a passive cache read should
 * `discoveryRunning.filter { !it }.first()` before [Pkcs11Discoverer.getCachedTokens] so the
 * cache is fully populated by any in-flight producer before being read.
 */
class Pkcs11DiscoverySignal {

	/**
	 * Guards [activeDiscoveryCount] and each write of [_discoveryRunning], so that the flag a
	 * cycle's [beginDiscovery] or [endDiscovery] writes is always the one its count calls for:
	 * a cycle that ends while another begins can no longer write `false` after the other has
	 * written `true`.
	 */
	private val lock = Any()

	/**
	 * Reference count of concurrently in-flight discovery cycles, changed only under [lock].
	 * Drives [discoveryRunning], which is `true` while it is above zero, so concurrent callers
	 * don't briefly observe a false gap between back-to-back cycles.
	 */
	private var activeDiscoveryCount = 0

	/**
	 * Backing mutable flow for [discoveryRunning].  Modified only via [beginDiscovery] /
	 * [endDiscovery], under [lock], so the refcount and the flag stay coherent.
	 */
	private val _discoveryRunning = MutableStateFlow(false)

	/**
	 * `true` while at least one discovery cycle is in flight, `false` when none is.
	 *
	 * Initial value is `false` because the applications start warmup through
	 * [Pkcs11WarmupService.launchIn], which calls [beginDiscovery] before it returns, before the
	 * warmup's coroutine runs and before any command or dialog can read the cache.  Falling back
	 * to `false` (rather than an initial `true` that warmup later clears) avoids the "dialog
	 * spinner forever" failure mode if warmup is never launched.
	 */
	val discoveryRunning: StateFlow<Boolean> = _discoveryRunning.asStateFlow()

	/**
	 * Increment the discovery refcount, flipping [discoveryRunning] to `true` if this is the
	 * first in-flight cycle.
	 *
	 * Producers that don't go through [Pkcs11Discoverer.discoverTokens] (notably
	 * [Pkcs11WarmupService], which runs its own subprocess loop and writes through to the
	 * probe cache) must still call this so their in-progress state is published.  Pair every
	 * call with [endDiscovery] in a `finally` block to avoid leaking the flag at `true`.
	 */
	fun beginDiscovery() = changeActiveDiscoveries(1)

	/**
	 * Decrement the discovery refcount, flipping [discoveryRunning] to `false` when the last
	 * in-flight cycle ends.  See [beginDiscovery] for the usage contract.
	 */
	fun endDiscovery() = changeActiveDiscoveries(-1)

	/**
	 * Add [delta] to [activeDiscoveryCount] and set [discoveryRunning] from the new count, both
	 * under [lock], so that the flag is `true` once [beginDiscovery] has returned and until the
	 * matching [endDiscovery].
	 */
	private fun changeActiveDiscoveries(delta: Int) {
		synchronized(lock) {
			activeDiscoveryCount += delta
			_discoveryRunning.value = activeDiscoveryCount > 0
		}
	}
}
