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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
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
 * retried, within five minutes, without a restart; a check of the configuration that fails is
 * logged and leaves the cycle on the interval it had; and only the start logs the warm-up at INFO.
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
		val failure = TrustedListRefreshFailure.CustomList("Company TL", Clock.System.now())
		every { factory.forceRefreshTrustedSources() } returns failure

		schedulerOver(factory).refreshNow() shouldBe failure

		verifyOrder {
			factory.warmUpTrustedSources(any(), any())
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
		every { factory.warmUpTrustedSources(any(), any()) } throws FileNotFoundException("signer.cer")

		shouldThrow<FileNotFoundException> { schedulerOver(factory).refreshNow() }
	}

	test("refreshNow logs that error in one line and keeps its stack trace for DEBUG") {
		val factory = mockk<DssServiceFactory>(relaxed = true)
		every { factory.warmUpTrustedSources(any(), any()) } throws FileNotFoundException("signer.cer")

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
