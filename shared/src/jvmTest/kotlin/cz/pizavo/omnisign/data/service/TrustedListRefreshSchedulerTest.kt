package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.DssServiceFactory
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [TrustedListRefreshScheduler.nextRefreshDelay]: healthy trust waits the full
 * configured interval, a source that failed to load is retried sooner, and a persistently
 * failing source falls back to the normal cadence after enough fast retries rather than
 * being hammered.
 *
 * Also verifies that [TrustedListRefreshScheduler.refreshNow] primes the sources before the hard
 * refresh, returns the sources the hard refresh could not load, and passes on an error that keeps
 * the refresh from running, logging it in one line with its stack trace only at DEBUG; and that
 * priming hands the trusted-list cache the configured interval in milliseconds, raised to an hour
 * and saturating, never wrapping round, when it is too long to count.
 *
 * Last, it runs the refresh cycle in virtual time over a mocked factory: an unchanged
 * configuration is refreshed once every interval, and trust that stays incomplete every five
 * minutes until the fast retries run out; a lowered or raised interval moves the next refresh, the
 * lists a changed configuration uses are warmed up, and trust that becomes incomplete meanwhile is
 * retried, within five minutes, without a restart; a first warm-up, a check of the configuration or
 * a refresh that fails is logged and the cycle goes on, with the next try after five minutes; only a
 * cancelled cycle shuts the downloads' executor down; and only the start logs the warm-up at INFO.
 * The start and each manual refresh apply the configured proxy, and the checks while the cycle
 * waits apply it only when its setting changed.
 */
class TrustedListRefreshSchedulerTest : FunSpec({

	val scheduler = TrustedListRefreshScheduler(mockk(relaxed = true), mockk(relaxed = true))
	val hour = 60L * 60L * 1000L
	val day = 24L * hour

	/**
	 * A scheduler over [factory] whose configuration enables nothing but the defaults, apart from a
	 * refresh interval of [intervalHours].
	 */
	fun schedulerOver(
		factory: DssServiceFactory,
		intervalHours: Long = GlobalConfig().trustedListRefreshIntervalHours,
	): TrustedListRefreshScheduler {
		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.getCurrentConfig() } returns
			AppConfig(global = GlobalConfig(trustedListRefreshIntervalHours = intervalHours))
		return TrustedListRefreshScheduler(factory, configRepository)
	}

	/** Run [block] and return every event the scheduler's logger emitted meanwhile, down to DEBUG. */
	suspend fun eventsLoggedDuring(block: suspend () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.service.TrustedListRefreshScheduler") as Logger
		val previousLevel = logbackLogger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		logbackLogger.level = Level.DEBUG
		try {
			block()
		} finally {
			logbackLogger.level = previousLevel
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.toList()
	}

	test("healthy trust waits the full configured interval") {
		scheduler.nextRefreshDelay(incompleteTrust = false, fastRetries = 0, configuredInterval = day) shouldBe day
	}

	test("incomplete trust retries sooner than the full interval") {
		val delay = scheduler.nextRefreshDelay(incompleteTrust = true, fastRetries = 0, configuredInterval = day)
		(delay in 1L until day) shouldBe true
	}

	test("a persistently failing source falls back to the full interval after enough retries") {
		scheduler.nextRefreshDelay(incompleteTrust = true, fastRetries = 100, configuredInterval = day) shouldBe day
	}

	test("the retry interval never exceeds the configured interval") {
		val oneMinute = 60L * 1000L
		scheduler.nextRefreshDelay(incompleteTrust = true, fastRetries = 0, configuredInterval = oneMinute) shouldBe oneMinute
	}

	test("refreshNow primes the sources and returns the ones the hard refresh could not load") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val failure = TrustedListRefreshFailure.CustomList("Company TL", "refused", Clock.System.now())
		every { factory.forceRefreshTrustedSources() } returns failure

		schedulerOver(factory).refreshNow() shouldBe failure

		verifyOrder {
			factory.warmUpTrustedSources(any(), any(), beforeHardRefresh = true)
			factory.forceRefreshTrustedSources()
		}
	}

	test("refreshNow returns null when the hard refresh loaded every source") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.forceRefreshTrustedSources() } returns null

		schedulerOver(factory).refreshNow() shouldBe null
	}

	test("refreshNow passes on an error that keeps the refresh from running") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.warmUpTrustedSources(any(), any(), any()) } throws FileNotFoundException("signer.cer")

		shouldThrow<FileNotFoundException> { schedulerOver(factory).refreshNow() }
	}

	test("refreshNow logs that error in one line and keeps its stack trace for DEBUG") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.warmUpTrustedSources(any(), any(), any()) } throws FileNotFoundException("signer.cer")

		val events = eventsLoggedDuring {
			shouldThrow<FileNotFoundException> { schedulerOver(factory).refreshNow() }
		}

		val error = events.single { it.level == Level.ERROR }
		error.formattedMessage shouldContain "java.io.FileNotFoundException: signer.cer"
		error.throwableProxy shouldBe null
		events.single { it.throwableProxy != null }.level shouldBe Level.DEBUG
	}

	test("the trusted-list cache expires after the configured interval, counted in milliseconds") {
		val factory = mockk<DssServiceFactory>(relaxed = true)

		schedulerOver(factory, intervalHours = 4).refreshNow()

		verify { factory.configureTrustedListRefreshInterval(4L * hour) }
	}

	test("an interval shorter than an hour is raised to an hour") {
		val factory = mockk<DssServiceFactory>(relaxed = true)

		schedulerOver(factory, intervalHours = 0).refreshNow()

		verify { factory.configureTrustedListRefreshInterval(hour) }
	}

	test("an interval too long to count in milliseconds saturates instead of wrapping round") {
		for (intervalHours in listOf(Long.MAX_VALUE / hour + 1, Long.MAX_VALUE)) {
			val factory = mockk<DssServiceFactory>(relaxed = true)

			schedulerOver(factory, intervalHours).refreshNow()

			verify { factory.configureTrustedListRefreshInterval(Long.MAX_VALUE) }
		}
	}

	/**
	 * A scheduler over [factory] that finds the configuration [config] returns whenever it reads it,
	 * suspending first, as the file-backed repository does while it reads the file.
	 */
	fun schedulerReading(factory: DssServiceFactory, config: () -> AppConfig): TrustedListRefreshScheduler {
		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.getCurrentConfig() } coAnswers {
			yield()
			config()
		}
		return TrustedListRefreshScheduler(factory, configRepository)
	}

	/**
	 * A configuration that refreshes the lists every [intervalHours], uses [customTls] beside the EU LOTL and
	 * sends the downloads through [proxy].
	 */
	fun configWith(
		intervalHours: Long,
		customTls: List<CustomTrustedListConfig> = emptyList(),
		proxy: HttpProxyConfig? = null,
	) = AppConfig(
		global = GlobalConfig(
			validation = ValidationConfig(customTrustedLists = customTls),
			trustedListRefreshIntervalHours = intervalHours,
			proxy = proxy,
		)
	)

	test("an unchanged configuration is refreshed once every interval") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val scheduler = schedulerOver(factory, intervalHours = 4)

		runTest {
			backgroundScope.launch { scheduler.run() }

			advanceTimeBy(4.hours - 1.seconds)
			verify(exactly = 0) { factory.refreshTrustedSources() }
			advanceTimeBy(2.seconds)
			verify(exactly = 1) { factory.refreshTrustedSources() }
			advanceTimeBy(4.hours)
			verify(exactly = 2) { factory.refreshTrustedSources() }
		}
	}

	test("trust that stays incomplete is refreshed every five minutes six times, then every interval") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.hasIncompleteTrustedSources() } returns true
		val scheduler = schedulerOver(factory, intervalHours = 4)

		runTest {
			backgroundScope.launch { scheduler.run() }

			advanceTimeBy(30.minutes + 1.seconds)
			verify(exactly = 6) { factory.refreshTrustedSources() }
			advanceTimeBy(4.hours - 2.seconds)
			verify(exactly = 6) { factory.refreshTrustedSources() }
			advanceTimeBy(2.seconds)
			verify(exactly = 7) { factory.refreshTrustedSources() }
		}
	}

	test("a lowered interval brings the next refresh forward without a restart") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		var intervalHours = 24L
		val scheduler = schedulerReading(factory) { configWith(intervalHours) }

		runTest {
			backgroundScope.launch { scheduler.run() }
			runCurrent()
			intervalHours = 4

			advanceTimeBy(4.hours - 1.seconds)
			verify(exactly = 0) { factory.refreshTrustedSources() }
			verify { factory.configureTrustedListRefreshInterval(4L * hour) }
			advanceTimeBy(2.seconds)
			verify(exactly = 1) { factory.refreshTrustedSources() }
		}
	}

	test("a raised interval puts the next refresh off without a restart") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		var intervalHours = 4L
		val scheduler = schedulerReading(factory) { configWith(intervalHours) }

		runTest {
			backgroundScope.launch { scheduler.run() }
			runCurrent()
			intervalHours = 24

			advanceTimeBy(24.hours - 1.seconds)
			verify(exactly = 0) { factory.refreshTrustedSources() }
			advanceTimeBy(2.seconds)
			verify(exactly = 1) { factory.refreshTrustedSources() }
		}
	}

	test("the lists a changed configuration uses are warmed up within five minutes, before the next refresh") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val list = CustomTrustedListConfig("company-tl", "https://tl.omnisign.test/tl.xml", null)
		var customTls = listOf(list)
		val scheduler = schedulerReading(factory) { configWith(4, customTls) }

		runTest {
			backgroundScope.launch { scheduler.run() }
			runCurrent()
			verify { factory.warmUpTrustedSources(true, listOf(list)) }
			customTls = emptyList()

			advanceTimeBy(5.minutes + 1.seconds)

			verify { factory.warmUpTrustedSources(true, emptyList()) }
			verify(exactly = 0) { factory.refreshTrustedSources() }
		}
	}

	test("the start and each refreshNow apply the configured proxy, which reads its stored password again") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val proxy = HttpProxyConfig(host = "proxy.omnisign.test", port = 3128)
		val scheduler = schedulerReading(factory) { configWith(4, proxy = proxy) }

		runTest {
			backgroundScope.launch { scheduler.run() }
			runCurrent()
			verify(exactly = 1) { factory.configureProxy(proxy) }

			scheduler.refreshNow()
			scheduler.refreshNow()

			verify(exactly = 3) { factory.configureProxy(proxy) }
		}
	}

	test("while the cycle waits, the proxy is applied again only when its setting changed") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val first = HttpProxyConfig(host = "proxy.omnisign.test", port = 3128)
		val second = first.copy(port = 8080)
		var proxy: HttpProxyConfig? = first
		val scheduler = schedulerReading(factory) { configWith(4, proxy = proxy) }

		runTest {
			backgroundScope.launch { scheduler.run() }
			runCurrent()

			advanceTimeBy(15.minutes + 1.seconds)
			verify(exactly = 1) { factory.configureProxy(first) }
			verify(exactly = 1) { factory.configureProxy(any()) }

			proxy = second
			advanceTimeBy(5.minutes)
			proxy = null
			advanceTimeBy(5.minutes)
			advanceTimeBy(5.minutes)

			verifyOrder {
				factory.configureProxy(first)
				factory.configureProxy(second)
				factory.configureProxy(null)
			}
			verify(exactly = 3) { factory.configureProxy(any()) }
		}
	}

	test("trust that becomes incomplete while the cycle waits is retried within five minutes") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val scheduler = schedulerOver(factory, intervalHours = 4)

		runTest {
			backgroundScope.launch { scheduler.run() }
			runCurrent()
			every { factory.hasIncompleteTrustedSources() } returns true

			advanceTimeBy(5.minutes + 1.seconds)

			verify(exactly = 1) { factory.refreshTrustedSources() }
		}
	}

	test("a check of the configuration that fails is logged in one line and the cycle goes on with its interval") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val scheduler = schedulerOver(factory, intervalHours = 4)

		val events = eventsLoggedDuring {
			runTest {
				backgroundScope.launch { scheduler.run() }
				runCurrent()
				every { factory.warmUpTrustedSources(any(), any()) } throws FileNotFoundException("signer.cer")

				advanceTimeBy(4.hours + 1.seconds)

				verify(exactly = 1) { factory.refreshTrustedSources() }
			}
		}

		val warning = events.first { it.level == Level.WARN }
		warning.formattedMessage shouldContain "java.io.FileNotFoundException: signer.cer"
		warning.throwableProxy shouldBe null
		events.filter { it.throwableProxy != null }.map { it.level to it.formattedMessage }.distinct() shouldBe
			listOf(Level.DEBUG to "Stack trace of the failed trusted-list configuration check")
	}

	test("a first warm-up that fails is logged in one line and tried again after five minutes") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.warmUpTrustedSources(any(), any()) } throws FileNotFoundException("signer.cer") andThen Unit
		val scheduler = schedulerOver(factory, intervalHours = 6)

		val events = eventsLoggedDuring {
			runTest {
				backgroundScope.launch { scheduler.run() }
				runCurrent()
				verify(exactly = 1) { factory.warmUpTrustedSources(any(), any()) }

				advanceTimeBy(5.minutes + 1.seconds)

				verify(exactly = 2) { factory.warmUpTrustedSources(any(), any()) }
				verify(exactly = 0) { factory.shutdownTrustedSources() }
			}
		}

		val warning = events.single { it.level == Level.WARN }
		warning.formattedMessage shouldBe
			"The trusted-list warmup failed; the refresh cycle goes on: java.io.FileNotFoundException: signer.cer"
		warning.throwableProxy shouldBe null
		events.single { it.throwableProxy != null }.level shouldBe Level.DEBUG
	}

	test("a warm-up that keeps failing leaves the cycle on the configured interval") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.warmUpTrustedSources(any(), any()) } throws FileNotFoundException("signer.cer")
		var intervalHours = 6L
		val scheduler = schedulerReading(factory) { configWith(intervalHours) }

		runTest {
			backgroundScope.launch { scheduler.run() }

			advanceTimeBy(6.hours - 1.seconds)
			verify(exactly = 0) { factory.refreshTrustedSources() }
			advanceTimeBy(2.seconds)
			verify(exactly = 1) { factory.refreshTrustedSources() }

			intervalHours = 2
			advanceTimeBy(2.hours)
			verify(exactly = 2) { factory.refreshTrustedSources() }
		}
	}

	test("a configuration that cannot be read leaves the cycle on the default interval until it can be") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		var readable = false
		val scheduler = schedulerReading(factory) {
			if (readable) configWith(intervalHours = 1) else throw IOException("config.json")
		}

		runTest {
			backgroundScope.launch { scheduler.run() }

			advanceTimeBy(GlobalConfig().trustedListRefreshIntervalHours.hours - 1.seconds)
			verify(exactly = 0) { factory.refreshTrustedSources() }
			advanceTimeBy(2.seconds)
			verify(exactly = 1) { factory.refreshTrustedSources() }

			readable = true
			advanceTimeBy(1.hours)
			verify(exactly = 2) { factory.refreshTrustedSources() }
		}
	}

	test("a refresh that fails is logged and tried every five minutes, six times in all, then every interval") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.refreshTrustedSources() } throws IOException("offline")
		val scheduler = schedulerOver(factory, intervalHours = 4)

		val events = eventsLoggedDuring {
			runTest {
				backgroundScope.launch { scheduler.run() }

				advanceTimeBy(4.hours + 1.seconds)
				verify(exactly = 1) { factory.refreshTrustedSources() }
				advanceTimeBy(25.minutes)
				verify(exactly = 6) { factory.refreshTrustedSources() }
				advanceTimeBy(4.hours - 2.seconds)
				verify(exactly = 6) { factory.refreshTrustedSources() }
				advanceTimeBy(2.seconds)
				verify(exactly = 7) { factory.refreshTrustedSources() }
				verify(exactly = 0) { factory.shutdownTrustedSources() }
			}
		}

		val warnings = events.filter { it.level == Level.WARN }
		warnings.map { it.formattedMessage } shouldBe
			List(7) { "The trusted-list refresh failed; the refresh cycle goes on: java.io.IOException: offline" }
		warnings.mapNotNull { it.throwableProxy } shouldBe emptyList()
		events.filter { it.throwableProxy != null }.map { it.level to it.formattedMessage }.distinct() shouldBe
			listOf(Level.DEBUG to "Stack trace of the failed trusted-list refresh")
	}

	test("a refresh that runs through again puts the cycle back on its interval, with every retry left") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		var offline = true
		every { factory.refreshTrustedSources() } answers { if (offline) throw IOException("offline") }
		val scheduler = schedulerOver(factory, intervalHours = 4)

		runTest {
			backgroundScope.launch { scheduler.run() }

			advanceTimeBy(4.hours + 15.minutes + 1.seconds)
			verify(exactly = 4) { factory.refreshTrustedSources() }
			offline = false
			advanceTimeBy(5.minutes)
			verify(exactly = 5) { factory.refreshTrustedSources() }
			advanceTimeBy(4.hours - 2.seconds)
			verify(exactly = 5) { factory.refreshTrustedSources() }

			offline = true
			advanceTimeBy(2.seconds)
			verify(exactly = 6) { factory.refreshTrustedSources() }
			advanceTimeBy(25.minutes)
			verify(exactly = 11) { factory.refreshTrustedSources() }
		}
	}

	test("a download that was cancelled is a failed refresh, not the end of the cycle") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.refreshTrustedSources() } throws CancellationException("download cancelled") andThen Unit
		val scheduler = schedulerOver(factory, intervalHours = 4)

		runTest {
			backgroundScope.launch { scheduler.run() }

			advanceTimeBy(4.hours + 5.minutes + 1.seconds)

			verify(exactly = 2) { factory.refreshTrustedSources() }
			verify(exactly = 0) { factory.shutdownTrustedSources() }
		}
	}

	test("a cancelled cycle shuts the downloads' executor down") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val scheduler = schedulerOver(factory)

		runTest {
			val cycle = launch { scheduler.run() }
			runCurrent()
			verify(exactly = 0) { factory.shutdownTrustedSources() }

			cycle.cancelAndJoin()

			verify(exactly = 1) { factory.shutdownTrustedSources() }
		}
	}

	test("a cycle cancelled during a refresh that then fails ends quietly") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val scheduler = schedulerOver(factory)
		lateinit var cycle: Job
		every { factory.refreshTrustedSources() } answers {
			cycle.cancel()
			throw IOException("executor shut down")
		}

		val events = eventsLoggedDuring {
			runTest {
				cycle = launch { scheduler.run() }
				cycle.join()
			}
		}

		verify(exactly = 1) { factory.refreshTrustedSources() }
		verify(exactly = 1) { factory.shutdownTrustedSources() }
		events.filter { it.level == Level.WARN } shouldBe emptyList()
	}

	test("a cycle that an error ends leaves the executor to the downloads still to come") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.refreshTrustedSources() } throws NoClassDefFoundError("javax/xml/crypto/Missing")
		val scheduler = schedulerOver(factory)

		runTest { shouldThrow<NoClassDefFoundError> { scheduler.run() } }

		verify(exactly = 0) { factory.shutdownTrustedSources() }
	}

	test("only the start logs the warm-up at INFO; reading the configuration again logs it at DEBUG") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		val scheduler = schedulerOver(factory)

		val warmUps = eventsLoggedDuring {
			runTest {
				backgroundScope.launch { scheduler.run() }
				advanceTimeBy(1.hours)
			}
		}.filter { it.formattedMessage.startsWith("Warming trusted lists") }

		warmUps.count { it.level == Level.INFO } shouldBe 1
		warmUps.count { it.level == Level.DEBUG } shouldBe 11
		warmUps.map { it.formattedMessage }.distinct() shouldBe listOf(
			"Warming trusted lists (EU LOTL=true, 0 custom), " +
				"refresh every ${GlobalConfig().trustedListRefreshIntervalHours}h"
		)
	}
})
