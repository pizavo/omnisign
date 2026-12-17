package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Verifies [Pkcs11WarmupService] orchestration: the candidates it collects, subprocess result
 * handling, the second probe of a library whose probe timed out, [Pkcs11CrashBlacklist] updates,
 * the identities it primes [Pkcs11ProbeCache] with, parallelism cap, and signal lifecycle.
 *
 * The probe seam is the injected [Pkcs11Prober] mock — warmup branches on the
 * [Pkcs11SubprocessResult] it returns and parses successes via [Pkcs11Prober.parseIdentities].
 * Candidate enumeration is the injected [Pkcs11CandidateCollector] mock, and the
 * discovery-running bracket is the injected [Pkcs11DiscoverySignal] mock.
 */
class Pkcs11WarmupServiceTest : FunSpec({

	afterEach { unmockkAll() }

	/**
	 * Build a [Pkcs11CrashBlacklist] whose threshold is `1` so a single recorded crash
	 * already counts as blacklisted.  Lets the warmup tests focus on the warmup → blacklist
	 * plumbing without entangling them with the threshold/decay semantics, which are tested
	 * directly in [Pkcs11CrashBlacklistTest].
	 */
	fun newImmediateBlacklist() = Pkcs11CrashBlacklist(crashThreshold = 1)

	/**
	 * A relaxed [Pkcs11ProbeCache] mock.  Warmup only reads its [Pkcs11ProbeCache.generation]
	 * before each probe and calls [Pkcs11ProbeCache.primeCache] on a successful probe, which
	 * most of these tests don't assert, so a no-op stand-in keeps them focused on the warmup →
	 * blacklist plumbing.
	 */
	fun newProbeCache() = mockk<Pkcs11ProbeCache>(relaxed = true)

	/**
	 * A relaxed [Pkcs11DiscoverySignal] mock so begin/endDiscovery are recorded for the
	 * lifecycle tests and no-ops for the rest.
	 */
	fun newDiscoverySignal() = mockk<Pkcs11DiscoverySignal>(relaxUnitFun = true)

	/** Run [block] and return the warnings the warmup service logged meanwhile. */
	suspend fun warningsLoggedDuring(block: suspend () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(Pkcs11WarmupService::class.java.name) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	val eTokenIdentities = listOf(
		Pkcs11TokenIdentity(label = "eToken", serialNumber = "SN-1", libraryPath = "/test/etoken.so"),
	)

	/**
	 * Run a warmup over the one library `/test/etoken.so`, whose probe runs [duringProbe] and
	 * then finds `eTokenIdentities`, and return the real [Pkcs11ProbeCache] the warmup primed.
	 */
	suspend fun warmupOfEToken(duringProbe: (Pkcs11ProbeCache) -> Unit): Pkcs11ProbeCache {
		val probeCache = Pkcs11ProbeCache(prober = mockk())
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("eToken" to "/test/etoken.so")
		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/etoken.so", any()) } answers {
			duringProbe(probeCache)
			Pkcs11SubprocessResult.Success(pid = 400L, stdout = "eToken\tSN-1\t0\n")
		}
		every { prober.parseIdentities("eToken\tSN-1\t0\n", "/test/etoken.so") } returns eTokenIdentities

		Pkcs11WarmupService(
			collector, probeCache, prober, Pkcs11CrashBlacklist(), MutableStateFlow(false), newDiscoverySignal(),
		).warmup()
		return probeCache
	}

	test("warmup primes the probe cache with the identities its probe found") {
		warmupOfEToken {}.cachedProbes() shouldBe mapOf("/test/etoken.so" to eTokenIdentities)
	}

	test("warmup leaves out of the probe cache what its probe read before a PC/SC event cleared it") {
		warmupOfEToken { it.invalidateProbes() }.cachedProbes() shouldBe emptyMap()
	}

	test("warmup leaves a successful library off the blacklist") {
		val blacklist = newImmediateBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Safe Lib" to "/test/safe.so")
		val signal = MutableStateFlow(false)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/safe.so", any()) } returns
				Pkcs11SubprocessResult.Success(pid = 200L, stdout = "")
		every { prober.parseIdentities(any(), any()) } returns emptyList()

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		blacklist.isCrashed("/test/safe.so").shouldBeFalse()
		signal.value.shouldBeTrue()
	}

	test("warmup blacklists a library whose subprocess crashes") {
		val blacklist = newImmediateBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Crash Lib" to "/test/crash.so")
		val signal = MutableStateFlow(false)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/crash.so", any()) } returns
				Pkcs11SubprocessResult.Crashed(pid = 201L, exitCode = 139, stderr = "SIGSEGV")

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		blacklist.isCrashed("/test/crash.so").shouldBeTrue()
		signal.value.shouldBeTrue()
	}

	test("warmup does not blacklist a timed-out library") {
		val blacklist = newImmediateBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Hung Lib" to "/test/hung.so")
		val signal = MutableStateFlow(false)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/hung.so", any()) } returns
				Pkcs11SubprocessResult.TimedOut(pid = 202L)

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		blacklist.isCrashed("/test/hung.so").shouldBeFalse()
		signal.value.shouldBeTrue()
	}

	test("warmup probes a library whose probe timed out once more and primes the cache with what it finds") {
		val probeCache = Pkcs11ProbeCache(prober = mockk())
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("eToken" to "/test/etoken.so")
		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/etoken.so", any()) } returnsMany listOf(
			Pkcs11SubprocessResult.TimedOut(pid = 210L),
			Pkcs11SubprocessResult.Success(pid = 211L, stdout = "eToken\tSN-1\t0\n"),
		)
		every { prober.parseIdentities("eToken\tSN-1\t0\n", "/test/etoken.so") } returns eTokenIdentities

		Pkcs11WarmupService(
			collector, probeCache, prober, Pkcs11CrashBlacklist(), MutableStateFlow(false), newDiscoverySignal(),
		).warmup()

		probeCache.cachedProbes() shouldBe mapOf("/test/etoken.so" to eTokenIdentities)
		verify(exactly = 2) { prober.runProbe("/test/etoken.so", any()) }
	}

	test("warmup probes a library that keeps timing out twice, and once more only the libraries that timed out") {
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf(
			"Hung Lib" to "/test/hung.so",
			"Crash Lib" to "/test/crash.so",
			"Safe Lib" to "/test/safe.so",
			"No Cmd" to "/test/nocmd.so",
		)
		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/hung.so", any()) } returns Pkcs11SubprocessResult.TimedOut(pid = 220L)
		every { prober.runProbe("/test/crash.so", any()) } returns
				Pkcs11SubprocessResult.Crashed(pid = 221L, exitCode = 139, stderr = "")
		every { prober.runProbe("/test/safe.so", any()) } returns Pkcs11SubprocessResult.Success(pid = 222L, stdout = "")
		every { prober.runProbe("/test/nocmd.so", any()) } returns null
		every { prober.parseIdentities(any(), any()) } returns emptyList()

		Pkcs11WarmupService(
			collector, newProbeCache(), prober, Pkcs11CrashBlacklist(), MutableStateFlow(false), newDiscoverySignal(),
		).warmup()

		verify(exactly = 2) { prober.runProbe("/test/hung.so", any()) }
		verify(exactly = 1) { prober.runProbe("/test/crash.so", any()) }
		verify(exactly = 1) { prober.runProbe("/test/safe.so", any()) }
		verify(exactly = 1) { prober.runProbe("/test/nocmd.so", any()) }
	}

	test("warmup logs that it probes a timed-out library once more, and how one that times out again comes back") {
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Hung Lib" to "/test/hung.so")
		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/hung.so", any()) } returnsMany listOf(
			Pkcs11SubprocessResult.TimedOut(pid = 240L),
			Pkcs11SubprocessResult.TimedOut(pid = 241L),
		)

		val warnings = warningsLoggedDuring {
			Pkcs11WarmupService(
				collector, newProbeCache(), prober, Pkcs11CrashBlacklist(), MutableStateFlow(false),
				newDiscoverySignal(),
			).warmup()
		}

		warnings.size shouldBe 2
		warnings[0] shouldContain "pid=240"
		warnings[0] shouldContain "probing it once more after the other libraries"
		warnings[1] shouldContain "pid=241"
		warnings[1] shouldContain "timed out again"
		warnings[1] shouldContain "not probed again until a card or reader event or a manual rescan"
	}

	test("warmup probes a library once more within its discovery bracket") {
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Hung Lib" to "/test/hung.so")
		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/hung.so", any()) } returns Pkcs11SubprocessResult.TimedOut(pid = 230L)
		val discoverySignal = newDiscoverySignal()

		Pkcs11WarmupService(
			collector, newProbeCache(), prober, Pkcs11CrashBlacklist(), MutableStateFlow(false), discoverySignal,
		).warmup()

		verifyOrder {
			discoverySignal.beginDiscovery()
			prober.runProbe("/test/hung.so", any())
			prober.runProbe("/test/hung.so", any())
			discoverySignal.endDiscovery()
		}
	}

	test("warmup leaves library off blacklist when command cannot be resolved") {
		val blacklist = newImmediateBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("No Cmd" to "/test/nocmd.so")
		val signal = MutableStateFlow(false)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/nocmd.so", any()) } returns null

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		blacklist.isCrashed("/test/nocmd.so").shouldBeFalse()
		signal.value.shouldBeTrue()
	}

	test("warmup sets signal to true even when all candidates crash") {
		val blacklist = newImmediateBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf(
			"Lib A" to "/test/a.so",
			"Lib B" to "/test/b.so",
		)
		val signal = MutableStateFlow(false)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe(any(), any()) } returns
				Pkcs11SubprocessResult.Crashed(pid = 300L, exitCode = 134, stderr = "")

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		blacklist.isCrashed("/test/a.so").shouldBeTrue()
		blacklist.isCrashed("/test/b.so").shouldBeTrue()
		signal.value.shouldBeTrue()
	}

	test("warmup honours maxParallelism — only that many probes run concurrently") {
		val blacklist = Pkcs11CrashBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns
				(1..6).map { "Lib $it" to "/test/lib-$it.so" }
		val signal = MutableStateFlow(false)

		val concurrent = java.util.concurrent.atomic.AtomicInteger(0)
		val peak = java.util.concurrent.atomic.AtomicInteger(0)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe(any(), any()) } answers {
			val now = concurrent.incrementAndGet()
			peak.updateAndGet { kotlin.math.max(it, now) }
			Thread.sleep(50)
			concurrent.decrementAndGet()
			Pkcs11SubprocessResult.Success(pid = 1L, stdout = "")
		}
		every { prober.parseIdentities(any(), any()) } returns emptyList()

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal(), maxParallelism = 2)
			.warmup()

		(peak.get() <= 2) shouldBe true
		signal.value.shouldBeTrue()
	}

	test("warmup skips when signal is already true") {
		val blacklist = Pkcs11CrashBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		val prober = mockk<Pkcs11Prober>()
		val signal = MutableStateFlow(true)

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		verify(exactly = 0) { collector.collectCandidates(any(), any()) }
	}

	test("warmup collects the candidates of the drop directory it was built with and of the libraries it is given") {
		val dropDirectory = File("/test/pkcs11-drop")
		val userLibraries = listOf("Vendor" to "/test/vendor.so")
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns emptyList()

		Pkcs11WarmupService(
			collector, newProbeCache(), mockk(), Pkcs11CrashBlacklist(), MutableStateFlow(false), newDiscoverySignal(),
			appDataPkcs11Dir = dropDirectory,
		).warmup(userLibraries)

		verify(exactly = 1) { collector.collectCandidates(dropDirectory, userLibraries) }
	}

	test("a warmup of a configuration probes its libraries within the probe timeout it configures") {
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Vendor" to "/test/vendor.so")
		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/vendor.so", any()) } returns
				Pkcs11SubprocessResult.Success(pid = 300L, stdout = "")
		every { prober.parseIdentities(any(), any()) } returns emptyList()
		val probeTimeout = Pkcs11ProbeTimeout()
		val config = AppConfig(
			global = GlobalConfig(
				customPkcs11Libraries = listOf(CustomPkcs11Library(name = "Vendor", path = "/test/vendor.so")),
				pkcs11ProbeTimeoutSeconds = 45,
			),
		)

		Pkcs11WarmupService(
			collector, newProbeCache(), prober, Pkcs11CrashBlacklist(), MutableStateFlow(false), newDiscoverySignal(),
			probeTimeout = probeTimeout,
		).warmup(config)

		verify(exactly = 1) { collector.collectCandidates(null, listOf("Vendor" to "/test/vendor.so")) }
		verify(exactly = 1) { prober.runProbe("/test/vendor.so", 45L) }
		probeTimeout.seconds shouldBe 45L
	}

	test("warmup sets signal to true when no candidates found") {
		val blacklist = Pkcs11CrashBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns emptyList()
		val prober = mockk<Pkcs11Prober>()
		val signal = MutableStateFlow(false)

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		signal.value.shouldBeTrue()
	}

	test("warmup blacklists library when subprocess throws exception") {
		val blacklist = newImmediateBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns listOf("Error Lib" to "/test/error.so")
		val signal = MutableStateFlow(false)

		val prober = mockk<Pkcs11Prober>()
		every { prober.runProbe("/test/error.so", any()) } throws RuntimeException("process failed")

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, newDiscoverySignal()).warmup()

		blacklist.isCrashed("/test/error.so").shouldBeTrue()
		signal.value.shouldBeTrue()
	}

	test("warmup wraps the validation pass in begin/endDiscovery so the unified flag is published") {
		val blacklist = Pkcs11CrashBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } returns emptyList()
		val prober = mockk<Pkcs11Prober>()
		val signal = MutableStateFlow(false)
		val discoverySignal = newDiscoverySignal()

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, discoverySignal).warmup()

		verifyOrder {
			discoverySignal.beginDiscovery()
			collector.collectCandidates(any(), any())
			discoverySignal.endDiscovery()
		}
	}

	test("warmup calls endDiscovery even when the pass throws so the flag does not get stuck") {
		val blacklist = Pkcs11CrashBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		every { collector.collectCandidates(any(), any()) } throws RuntimeException("enumeration failed")
		val prober = mockk<Pkcs11Prober>()
		val signal = MutableStateFlow(false)
		val discoverySignal = newDiscoverySignal()

		runCatching {
			Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, discoverySignal).warmup()
		}

		verify(exactly = 1) { discoverySignal.beginDiscovery() }
		verify(exactly = 1) { discoverySignal.endDiscovery() }
	}

	test("warmup skips begin/endDiscovery when the signal already says warmup is done") {
		val blacklist = Pkcs11CrashBlacklist()
		val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true)
		val prober = mockk<Pkcs11Prober>()
		val signal = MutableStateFlow(true)
		val discoverySignal = newDiscoverySignal()

		Pkcs11WarmupService(collector, newProbeCache(), prober, blacklist, signal, discoverySignal).warmup()

		verify(exactly = 0) { discoverySignal.beginDiscovery() }
		verify(exactly = 0) { discoverySignal.endDiscovery() }
	}
})
