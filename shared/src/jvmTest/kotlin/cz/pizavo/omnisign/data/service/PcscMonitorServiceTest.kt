package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.security.Security
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.smartcardio.ATR
import javax.smartcardio.Card
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals

/**
 * Verifies [PcscMonitorService.currentReaders] tolerates failures gracefully, shapes the
 * snapshots correctly, and recovers from the JDK stale-PC/SC-context defect via
 * [PcscContextRecovery], and that the watcher waits for a PC/SC stack it cannot reach and stops
 * on a failure it cannot classify and when the monitor is closed.
 *
 * The readers are mocks, and the one terminal factory built is a [FakeTerminalFactorySpi] of a
 * type only this spec's provider offers, so these tests never reach the real smart-card stack.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PcscMonitorServiceTest : FunSpec({

	beforeSpec { Security.addProvider(FakeTerminalFactorySpi.Registration()) }

	afterSpec { Security.removeProvider(FakeTerminalFactorySpi.NAME) }

	afterEach { unmockkAll() }

	/**
	 * A recovery that classifies failures as the real one does but reaches neither the JDK's
	 * context nor its terminal factories: its reset finds no class, and no provider offers its
	 * terminal type.
	 */
	fun inertRecovery() = PcscContextRecovery(
		terminalsClassName = "cz.pizavo.omnisign.data.service.MissingPcscTerminals",
		terminalType = "OmniSign-None",
	)

	/** Run [block] and return every event the monitor's logger emitted meanwhile, down to DEBUG. */
	suspend fun eventsLoggedDuring(block: suspend () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger(PcscMonitorService::class.java.name) as Logger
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

	/**
	 * Start the watcher of [service], which runs on [scope], wait until it has asked [terminals]
	 * for a change, close the service, and wait at most five seconds for the watcher to end.
	 */
	suspend fun closeOncePolled(service: PcscMonitorService, scope: CoroutineScope, terminals: CardTerminals) {
		service.events
		verify(timeout = 5_000) { terminals.waitForChange(any()) }
		val watcher = scope.coroutineContext.job.children.single()
		service.close()
		withTimeout(5_000) { watcher.join() }
	}

	test("currentReaders returns empty list when terminals provider returns null") {
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { null })
		service.currentReaders().shouldBeEmpty()
	}

	test("currentReaders returns empty list when terminals provider throws") {
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { error("pcscd unreachable") })
		service.currentReaders().shouldBeEmpty()
	}

	test("currentReaders returns empty when a stale context cannot be reset") {
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } throws CardException("SCARD_E_NO_SERVICE")
		val recovery = mockk<PcscContextRecovery>()
		every { recovery.isStaleContext(any()) } returns true
		every { recovery.resetContext() } returns false

		val service = PcscMonitorService(terminalsProvider = { terminals }, recovery = recovery)

		service.currentReaders().shouldBeEmpty()
		verify(exactly = 1) { recovery.resetContext() }
		verify(exactly = 1) { terminals.list() }
	}

	test("currentReaders recovers and re-enumerates after a stale context is reset") {
		val reader = mockk<CardTerminal>()
		every { reader.name } returns "Recovered Reader"
		every { reader.isCardPresent } returns false

		val terminals = mockk<CardTerminals>()
		var calls = 0
		every { terminals.list() } answers {
			calls++
			if (calls == 1) throw CardException("SCARD_E_SERVICE_STOPPED")
			listOf(reader)
		}
		val recovery = mockk<PcscContextRecovery>()
		every { recovery.isStaleContext(any()) } returns true
		every { recovery.resetContext() } returns true

		val service = PcscMonitorService(terminalsProvider = { terminals }, recovery = recovery)

		val readers = service.currentReaders()

		readers shouldHaveSize 1
		readers[0] shouldBe PcscReader(name = "Recovered Reader", cardPresent = false, atrHex = null)
		verify(exactly = 1) { recovery.resetContext() }
		verify(exactly = 2) { terminals.list() }
	}

	test("currentReaders returns empty when enumeration still fails after a reset") {
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } throws CardException("SCARD_E_SERVICE_STOPPED")
		val recovery = mockk<PcscContextRecovery>()
		every { recovery.isStaleContext(any()) } returns true
		every { recovery.resetContext() } returns true

		val service = PcscMonitorService(terminalsProvider = { terminals }, recovery = recovery)

		service.currentReaders().shouldBeEmpty()
		verify(exactly = 1) { recovery.resetContext() }
		verify(exactly = 2) { terminals.list() }
	}

	test("currentReaders maps each terminal to a PcscReader snapshot") {
		val emptyReader = mockk<CardTerminal>()
		every { emptyReader.name } returns "Empty Reader"
		every { emptyReader.isCardPresent } returns false

		val cardReader = mockk<CardTerminal>()
		val card = mockk<Card>()
		val atr = ATR(byteArrayOf(0x3B, 0x66.toByte(), 0x00))
		every { cardReader.name } returns "Card Reader"
		every { cardReader.isCardPresent } returns true
		every { cardReader.connect("*") } returns card
		every { card.atr } returns atr
		every { card.disconnect(false) } returns Unit

		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(emptyReader, cardReader)

		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals })

		val readers = service.currentReaders()

		readers shouldHaveSize 2
		readers[0] shouldBe PcscReader(name = "Empty Reader", cardPresent = false, atrHex = null)
		readers[1] shouldBe PcscReader(name = "Card Reader", cardPresent = true, atrHex = "3B6600")
	}

	test("currentReaders tolerates ATR read failure and reports cardPresent without ATR") {
		val reader = mockk<CardTerminal>()
		every { reader.name } returns "Mute Card Reader"
		every { reader.isCardPresent } returns true
		every { reader.connect("*") } throws CardException("Mute card")

		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)

		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals })

		val readers = service.currentReaders()

		readers shouldHaveSize 1
		readers[0] shouldBe PcscReader(name = "Mute Card Reader", cardPresent = true, atrHex = null)
	}

	test("watcher polls on SCARD_E_NO_READERS_AVAILABLE and emits ReaderConnected when a reader appears later") {
		runTest {
			val reader = mockk<CardTerminal>()
			every { reader.name } returns "Late Reader"
			every { reader.isCardPresent } returns false

			val readerPresent = AtomicBoolean(false)
			val terminals = mockk<CardTerminals>()
			every { terminals.list() } answers { if (readerPresent.get()) listOf(reader) else emptyList() }
			every { terminals.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_E_NO_READERS_AVAILABLE"))

			val recovery = mockk<PcscContextRecovery>()
			every { recovery.isStaleContext(any()) } returns false
			every { recovery.causeChainContains(any(), any()) } returns true

			val service = PcscMonitorService(
				terminalsProvider = { terminals },
				recovery = recovery,
				scope = backgroundScope,
			)

			val events = mutableListOf<PcscEvent>()
			backgroundScope.launch { service.events.collect { events += it } }

			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()
			events.shouldBeEmpty()

			readerPresent.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			events.any { it is PcscEvent.ReaderConnected } shouldBe true
		}
	}

	test("stale-context reset re-emits each card change that occurred during a stale window") {
		runTest {
			val cardPresent = AtomicBoolean(false)
			val reader = mockk<CardTerminal>()
			every { reader.name } returns "SafeNet Token JC 0"
			every { reader.isCardPresent } answers { cardPresent.get() }
			every { reader.connect("*") } throws CardException("mute")

			val terminals = mockk<CardTerminals>()
			every { terminals.list() } returns listOf(reader)
			every { terminals.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_E_SERVICE_STOPPED"))

			val recovery = mockk<PcscContextRecovery>()
			every { recovery.isStaleContext(any()) } returns true
			every { recovery.causeChainContains(any(), any()) } returns false
			every { recovery.resetContext() } returns true

			val service = PcscMonitorService(
				terminalsProvider = { terminals },
				recovery = recovery,
				scope = backgroundScope,
			)

			val events = mutableListOf<PcscEvent>()
			backgroundScope.launch { service.events.collect { events += it } }

			testScheduler.runCurrent()
			cardPresent.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()
			cardPresent.set(false)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			events shouldBe listOf(
				PcscEvent.CardInserted(PcscReader("SafeNet Token JC 0", cardPresent = true, atrHex = null)),
				PcscEvent.CardRemoved(PcscReader("SafeNet Token JC 0", cardPresent = false, atrHex = null)),
			)
		}
	}

	test("currentReaders opens the readers through a terminal factory of its recovery by default") {
		val reader = mockk<CardTerminal>()
		every { reader.name } returns "Reader 0"
		every { reader.isCardPresent } returns false
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		FakeTerminalFactorySpi.terminals = terminals
		FakeTerminalFactorySpi.failure = null

		val service = PcscMonitorService(recovery = PcscContextRecovery(terminalType = FakeTerminalFactorySpi.TYPE))

		service.currentReaders() shouldBe listOf(PcscReader(name = "Reader 0", cardPresent = false, atrHex = null))
	}

	test("watcher starts while the PC/SC stack is unreachable and reports its readers once it can be reached") {
		runTest {
			val cardPresent = AtomicBoolean(false)
			val reader = mockk<CardTerminal>()
			every { reader.name } returns "Late Reader"
			every { reader.isCardPresent } answers { cardPresent.get() }
			every { reader.connect("*") } throws CardException("mute")
			val terminals = mockk<CardTerminals>()
			every { terminals.list() } returns listOf(reader)
			every { terminals.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_E_NO_READERS_AVAILABLE"))
			val reachable = AtomicBoolean(false)

			val service = PcscMonitorService(
				recovery = inertRecovery(),
				terminalsProvider = { if (reachable.get()) terminals else null },
				scope = backgroundScope,
			)

			val events = mutableListOf<PcscEvent>()
			backgroundScope.launch { service.events.collect { events += it } }

			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()
			events.shouldBeEmpty()

			reachable.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()
			events shouldBe listOf(PcscEvent.ReaderConnected("Late Reader"))

			cardPresent.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			events shouldBe listOf(
				PcscEvent.ReaderConnected("Late Reader"),
				PcscEvent.CardInserted(PcscReader("Late Reader", cardPresent = true, atrHex = null)),
			)
		}
	}

	test("watcher stops when waitForChange fails for a reason it cannot classify") {
		runTest {
			val terminals = mockk<CardTerminals>()
			every { terminals.list() } returns emptyList()
			every { terminals.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_F_INTERNAL_ERROR"))

			val service = PcscMonitorService(
				recovery = inertRecovery(),
				terminalsProvider = { terminals },
				scope = backgroundScope,
			)

			backgroundScope.launch { service.events.collect {} }
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			verify(exactly = 1) { terminals.waitForChange(any()) }
		}
	}

	test("watcher keeps waiting when no readers open after a context reset, then emits the card inserted meanwhile") {
		runTest {
			val cardPresent = AtomicBoolean(false)
			val reader = mockk<CardTerminal>()
			every { reader.name } returns "Token Reader"
			every { reader.isCardPresent } answers { cardPresent.get() }
			every { reader.connect("*") } throws CardException("mute")

			val stale = mockk<CardTerminals>()
			every { stale.list() } returns listOf(reader)
			every { stale.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_E_SERVICE_STOPPED"))
			val reopened = mockk<CardTerminals>()
			every { reopened.list() } returns listOf(reader)
			every { reopened.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_E_NO_READERS_AVAILABLE"))

			val recovery = spyk(inertRecovery())
			every { recovery.resetContext() } returns true
			val opened = ArrayDeque(listOf(stale, null, null))

			val service = PcscMonitorService(
				recovery = recovery,
				terminalsProvider = { if (opened.isEmpty()) reopened else opened.removeFirst() },
				scope = backgroundScope,
			)

			val events = mutableListOf<PcscEvent>()
			backgroundScope.launch { service.events.collect { events += it } }

			testScheduler.runCurrent()
			cardPresent.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			events shouldBe listOf(PcscEvent.CardInserted(PcscReader("Token Reader", cardPresent = true, atrHex = null)))
			verify(exactly = 1) { recovery.resetContext() }
		}
	}

	test("watcher resets the context and goes on watching when Windows reports an invalid handle") {
		runTest {
			val cardPresent = AtomicBoolean(false)
			val reader = mockk<CardTerminal>()
			every { reader.name } returns "Token Reader"
			every { reader.isCardPresent } answers { cardPresent.get() }
			every { reader.connect("*") } throws CardException("mute")

			val stale = mockk<CardTerminals>()
			every { stale.list() } returns listOf(reader)
			every { stale.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("WINDOWS_ERROR_INVALID_HANDLE"))
			val reopened = mockk<CardTerminals>()
			every { reopened.list() } returns listOf(reader)
			every { reopened.waitForChange(any()) } throws
				CardException("waitForChange() failed", RuntimeException("SCARD_E_NO_READERS_AVAILABLE"))

			val recovery = spyk(inertRecovery())
			every { recovery.resetContext() } returns true
			val opened = ArrayDeque(listOf(stale))

			val service = PcscMonitorService(
				recovery = recovery,
				terminalsProvider = { opened.removeFirstOrNull() ?: reopened },
				scope = backgroundScope,
			)

			val events = mutableListOf<PcscEvent>()
			backgroundScope.launch { service.events.collect { events += it } }

			testScheduler.runCurrent()
			cardPresent.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			events shouldBe listOf(PcscEvent.CardInserted(PcscReader("Token Reader", cardPresent = true, atrHex = null)))
			verify(exactly = 1) { recovery.resetContext() }
		}
	}

	test("watcher polls while waitForChange finds no reader and emits ReaderConnected when one appears") {
		runTest {
			val reader = mockk<CardTerminal>()
			every { reader.name } returns "USB Reader"
			every { reader.isCardPresent } returns false
			val readerPresent = AtomicBoolean(false)
			val terminals = mockk<CardTerminals>()
			every { terminals.list() } answers { if (readerPresent.get()) listOf(reader) else emptyList() }
			every { terminals.waitForChange(any()) } throws IllegalStateException("No terminals available")

			val service = PcscMonitorService(
				recovery = inertRecovery(),
				terminalsProvider = { terminals },
				scope = backgroundScope,
			)

			val events = mutableListOf<PcscEvent>()
			backgroundScope.launch { service.events.collect { events += it } }

			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()
			readerPresent.set(true)
			testScheduler.advanceTimeBy(10_000)
			testScheduler.runCurrent()

			events shouldBe listOf(PcscEvent.ReaderConnected("USB Reader"))
		}
	}

	test("close stops a watcher whose readers report no change") {
		val reader = mockk<CardTerminal>()
		every { reader.name } returns "Reader 0"
		every { reader.isCardPresent } returns false
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		every { terminals.waitForChange(any()) } answers {
			Thread.sleep(10)
			false
		}
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope)

		closeOncePolled(service, scope, terminals)
	}

	test("close stops a watcher that polls an empty reader set, without logging a failure") {
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns emptyList()
		every { terminals.waitForChange(any()) } throws IllegalStateException("No terminals available")
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope)

		val events = eventsLoggedDuring { closeOncePolled(service, scope, terminals) }

		events.filter { it.level.isGreaterOrEqual(Level.WARN) }.shouldBeEmpty()
	}

	/**
	 * A reader named [name] that holds a card whose ATR it reads through a connection, so that a
	 * spec can count the connections the monitor makes.
	 */
	fun readerWithCard(name: String): CardTerminal {
		val card = mockk<Card>()
		every { card.atr } returns ATR(byteArrayOf(0x3B, 0x00))
		every { card.disconnect(false) } returns Unit
		return mockk<CardTerminal> {
			every { this@mockk.name } returns name
			every { isCardPresent } returns true
			every { connect("*") } returns card
		}
	}

	test("the watcher waits on its readers two seconds at a time by default") {
		val reader = mockk<CardTerminal>()
		every { reader.name } returns "Reader 0"
		every { reader.isCardPresent } returns false
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		every { terminals.waitForChange(any()) } answers {
			Thread.sleep(10)
			false
		}
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope)

		closeOncePolled(service, scope, terminals)

		verify { terminals.waitForChange(2_000L) }
		verify(exactly = 0) { terminals.waitForChange(neq(2_000L)) }
	}

	test("the watcher connects to no card on a turn whose readers and cards did not change") {
		val reader = readerWithCard("Reader 0")
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		every { terminals.waitForChange(any()) } answers {
			Thread.sleep(10)
			false
		}
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope)

		service.events
		verify(atLeast = 3, timeout = 5_000) { terminals.waitForChange(any()) }
		closeOncePolled(service, scope, terminals)

		verify(exactly = 1) { reader.connect("*") }
	}

	test("a turn whose wait reports a change reads the cards again") {
		val reader = readerWithCard("Reader 0")
		val terminals = mockk<CardTerminals>()
		val waits = AtomicInteger()
		every { terminals.list() } returns listOf(reader)
		every { terminals.waitForChange(any()) } answers {
			Thread.sleep(10)
			waits.incrementAndGet() == 1
		}
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope)

		service.events
		verify(atLeast = 3, timeout = 5_000) { terminals.waitForChange(any()) }
		closeOncePolled(service, scope, terminals)

		verify(exactly = 2) { reader.connect("*") }
	}

	test("a reader plugged in beside another during a wait that reports no change is reported after it") {
		val first = mockk<CardTerminal>()
		every { first.name } returns "Reader 0"
		every { first.isCardPresent } returns false
		val second = mockk<CardTerminal>()
		every { second.name } returns "Reader 1"
		every { second.isCardPresent } returns false
		val plugged = AtomicBoolean(false)
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } answers { if (plugged.get()) listOf(first, second) else listOf(first) }
		every { terminals.waitForChange(any()) } answers {
			Thread.sleep(10)
			false
		}
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val collectorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope)
		val events = CopyOnWriteArrayList<PcscEvent>()

		try {
			collectorScope.launch { service.events.collect { events += it } }
			verify(atLeast = 2, timeout = 5_000) { terminals.waitForChange(any()) }
			plugged.set(true)
			withTimeout(5_000) {
				while (PcscEvent.ReaderConnected("Reader 1") !in events) delay(10)
			}
			closeOncePolled(service, scope, terminals)
		} finally {
			collectorScope.cancel()
		}

		events.toList() shouldBe listOf(PcscEvent.ReaderConnected("Reader 1"))
	}
})
