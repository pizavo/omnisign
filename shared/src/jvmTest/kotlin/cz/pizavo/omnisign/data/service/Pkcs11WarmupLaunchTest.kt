package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a certificate listing ([DssTokenService.discoverTokens]) waits for a warmup started
 * through [Pkcs11WarmupService.launchIn] whatever the timing: when the listing starts before the
 * warmup's coroutine has run, while a probe times out and the warmup probes the library once more,
 * and when the warmup fails before it probes anything or is cancelled before it starts.
 *
 * The warmup, the discoverer and the token service share one real [Pkcs11DiscoverySignal] and one
 * real [Pkcs11ProbeCache], as the applications' Koin graph has them; the candidate collector and the
 * prober are mocks, so that no PC/SC context is opened and no probe process is started.
 */
class Pkcs11WarmupLaunchTest : FunSpec({

	val libraryPath = "/test/etoken.so"
	val probeOutput = "eToken\tSN-1\t0\n"

	/**
	 * A warmup and a token service over one discovery signal and probe cache, the library at
	 * `libraryPath` as their one candidate, and [prober] probing it.
	 */
	class Graph(val prober: Pkcs11Prober, libraryPath: String) {
		val collector = mockk<Pkcs11CandidateCollector>(relaxed = true) {
			every { collectCandidates(any(), any()) } returns listOf("eToken" to libraryPath)
		}
		val signal = Pkcs11DiscoverySignal()
		val warmupDone = MutableStateFlow(false)
		val probeCache = Pkcs11ProbeCache(prober = prober)
		val warmup = Pkcs11WarmupService(collector, probeCache, prober, Pkcs11CrashBlacklist(), warmupDone, signal)
		val tokenService = DssTokenService(
			mockk(),
			pkcs11Discoverer = Pkcs11Discoverer(
				probeCache = probeCache,
				candidateCollector = collector,
				discoverySignal = signal,
			),
			probeCache = probeCache,
			candidateCollector = collector,
			prober = prober,
		)

		/** The ids of the PKCS#11 tokens a listing finds, leaving out the operating system's store. */
		suspend fun listedPkcs11Tokens(): List<String> =
			tokenService.discoverTokens().shouldBeRight().filter { it.type == TokenType.PKCS11 }.map { it.id }
	}

	/** A prober whose probe of `libraryPath` runs [probe] and whose output names the token `SN-1`. */
	fun proberOf(probe: (call: Int) -> Pkcs11SubprocessResult): Pkcs11Prober {
		val calls = AtomicInteger()
		return mockk {
			every { runProbe(libraryPath, any()) } answers { probe(calls.incrementAndGet()) }
			every { parseIdentities(probeOutput, libraryPath) } returns listOf(
				Pkcs11TokenIdentity(label = "eToken", serialNumber = "SN-1", libraryPath = libraryPath),
			)
		}
	}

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

	test("a listing that starts before the warmup's coroutine has run waits for the warmup and lists its token") {
		runTest(timeout = 10.seconds) {
			val graph = Graph(proberOf { Pkcs11SubprocessResult.Success(pid = 1L, stdout = probeOutput) }, libraryPath)

			graph.warmup.launchIn(CoroutineScope(StandardTestDispatcher(testScheduler))) { AppConfig() }

			graph.listedPkcs11Tokens() shouldBe listOf("pkcs11-SN-1")
		}
	}

	test("a listing that starts while a probe times out waits for the warmup's second probe of that library") {
		val firstProbeRunning = CountDownLatch(1)
		val firstProbeMayEnd = CountDownLatch(1)
		val graph = Graph(
			proberOf { call ->
				if (call == 1) {
					firstProbeRunning.countDown()
					firstProbeMayEnd.await(5, TimeUnit.SECONDS)
					Pkcs11SubprocessResult.TimedOut(pid = 1L)
				} else {
					Pkcs11SubprocessResult.Success(pid = 2L, stdout = probeOutput)
				}
			},
			libraryPath,
		)

		val job = graph.warmup.launchIn(CoroutineScope(Dispatchers.IO)) { AppConfig() }
		firstProbeRunning.await(5, TimeUnit.SECONDS).shouldBeTrue()
		val tokens = withTimeout(10.seconds) {
			coroutineScope {
				val listing = async(Dispatchers.Default) { graph.listedPkcs11Tokens() }
				firstProbeMayEnd.countDown()
				listing.await()
			}
		}

		tokens shouldBe listOf("pkcs11-SN-1")
		job.join()
		verify(exactly = 2) { graph.prober.runProbe(libraryPath, any()) }
	}

	test("a listing that waits for a warmup whose configuration cannot be read goes on once the warmup has failed") {
		runTest(timeout = 10.seconds) {
			val graph = Graph(proberOf { Pkcs11SubprocessResult.Success(pid = 1L, stdout = probeOutput) }, libraryPath)

			graph.warmup.launchIn(CoroutineScope(StandardTestDispatcher(testScheduler))) {
				throw IOException("The configuration cannot be read")
			}

			val warnings = warningsLoggedDuring { graph.listedPkcs11Tokens().shouldBeEmpty() }
			warnings.single() shouldContain "no PKCS#11 token is listed until a card or reader event or a manual rescan"
			graph.signal.discoveryRunning.value.shouldBeFalse()
			graph.warmupDone.value.shouldBeTrue()
			verify(exactly = 0) { graph.prober.runProbe(any(), any()) }
		}
	}

	test("a warmup cancelled before it starts leaves no discovery reported running") {
		val graph = Graph(proberOf { Pkcs11SubprocessResult.Success(pid = 1L, stdout = probeOutput) }, libraryPath)
		val stoppedScope = CoroutineScope(Job()).also { it.cancel() }

		val job = graph.warmup.launchIn(stoppedScope) { AppConfig() }
		withTimeout(5.seconds) { job.join() }

		job.isCancelled.shouldBeTrue()
		graph.signal.discoveryRunning.value.shouldBeFalse()
		verify(exactly = 0) { graph.collector.collectCandidates(any(), any()) }
	}
})
