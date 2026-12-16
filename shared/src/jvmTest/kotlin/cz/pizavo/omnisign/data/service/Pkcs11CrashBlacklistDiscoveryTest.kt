package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Verifies that [Pkcs11CrashBlacklist], under its production defaults of three crashes within five
 * minutes, stops discovery from probing a PKCS#11 library that crashes on every probe, counting the
 * crashes of the probes that [Pkcs11ProbeCache.probeLibrary] runs as well as the warmup's.
 *
 * No probe subprocess is started: [Pkcs11SubprocessProber.runProbe] is stubbed on a spy, so the
 * prober's own handling of the outcome runs on the crash or timeout it is handed.
 */
class Pkcs11CrashBlacklistDiscoveryTest : FunSpec({

	afterEach { unmockkAll() }

	val library = "/test/crashing.so"

	/**
	 * A prober recording crashes in [blacklist] whose every probe ends as [outcome], by default a
	 * crash, as SafeNet's `libeTPKCS15.so` crashes in `C_Initialize` with no card present.
	 */
	fun prober(
		blacklist: Pkcs11CrashBlacklist,
		outcome: Pkcs11SubprocessResult =
			Pkcs11SubprocessResult.Crashed(pid = 300L, exitCode = 139, stderr = "SIGSEGV"),
	) = spyk(Pkcs11SubprocessProber(crashBlacklist = blacklist)).also {
		every { it.runProbe(any(), any()) } returns outcome
	}

	test("discovery stops probing a library once its probes have crashed three times") {
		val blacklist = Pkcs11CrashBlacklist()
		val prober = prober(blacklist)
		val probeCache = Pkcs11ProbeCache(blacklist, prober)

		repeat(4) { probeCache.probeLibrary(library).shouldBeEmpty() }

		blacklist.isCrashed(library).shouldBeTrue()
		verify(exactly = 3) { prober.runProbe(library, any()) }
	}

	test("a crash the warmup saw counts toward the same threshold as the crashes discovery sees") {
		val blacklist = Pkcs11CrashBlacklist()
		val prober = prober(blacklist)
		val probeCache = Pkcs11ProbeCache(blacklist, prober)
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Crashing" to library)
		Pkcs11WarmupService(
			collector, probeCache, prober, blacklist, MutableStateFlow(false), Pkcs11DiscoverySignal(),
		).warmup()

		repeat(3) { probeCache.probeLibrary(library) }

		blacklist.isCrashed(library).shouldBeTrue()
		verify(exactly = 3) { prober.runProbe(library, any()) }
	}

	test("a probe that times out records no crash, so the library is probed every time") {
		val blacklist = Pkcs11CrashBlacklist()
		val prober = prober(blacklist, Pkcs11SubprocessResult.TimedOut(pid = 301L))
		val probeCache = Pkcs11ProbeCache(blacklist, prober)

		repeat(4) { probeCache.probeLibrary(library).shouldBeEmpty() }

		blacklist.isCrashed(library).shouldBeFalse()
		verify(exactly = 4) { prober.runProbe(library, any()) }
	}
})
