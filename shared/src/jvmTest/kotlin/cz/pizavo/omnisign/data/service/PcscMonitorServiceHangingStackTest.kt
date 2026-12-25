package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.config.DefaultTestConfig
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * Verifies that a smart-card service, a reader or a card that does not answer holds up neither
 * [PcscMonitorService.currentReaders] nor the watcher behind [PcscMonitorService.events]: each call is given up after
 * the limit, no reader is taken for unplugged meanwhile, and the watcher reports what has changed once the stack
 * answers again.
 *
 * The readers are mocks whose calls wait for a [Gate] of the spec, so nothing reaches the real smart-card stack. Each
 * test ends after thirty seconds at the latest, and opens every gate it left shut.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PcscMonitorServiceHangingStackTest : FunSpec({

	defaultTestConfig = DefaultTestConfig(timeout = 30.seconds, blockingTest = true)

	val limit = 100.milliseconds
	val gates = mutableListOf<Gate>()

	/** A gate that lets calls pass until it is shut, and that is opened after the test. */
	fun gate() = Gate().also { gates += it }

	afterEach {
		gates.forEach { it.open() }
		gates.clear()
	}

	/** A recovery that classifies failures as the real one does but finds no context of the JDK to reset. */
	fun inertRecovery() = PcscContextRecovery(
		terminalsClassName = "cz.pizavo.omnisign.data.service.MissingPcscTerminals",
		terminalType = "OmniSign-None",
	)

	/**
	 * A reader named [name] that holds a card while [holdsCard] is set, which it tells once [presence] lets it, and
	 * whose card refuses a connection once [connection] lets it.
	 */
	fun reader(
		name: String,
		holdsCard: AtomicBoolean = AtomicBoolean(false),
		presence: Gate = gate(),
		connection: Gate = gate(),
	): CardTerminal {
		val reader = mockk<CardTerminal>()
		every { reader.name } returns name
		every { reader.isCardPresent } answers {
			presence.pass()
			holdsCard.get()
		}
		every { reader.connect("*") } answers {
			connection.pass()
			throw CardException("mute")
		}
		return reader
	}

	/**
	 * A stack that lists [readers] once [listing] lets it, and whose wait for a change finds none once [waiting] lets
	 * it.
	 */
	fun stack(readers: List<CardTerminal>, listing: Gate = gate(), waiting: Gate = gate()): CardTerminals {
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } answers {
			listing.pass()
			readers.toList()
		}
		every { terminals.waitForChange(any()) } answers {
			waiting.pass()
			throw IllegalStateException("No terminals available")
		}
		return terminals
	}

	/** The events of a monitor over [terminals], whose watcher runs in the virtual time of this scope. */
	fun TestScope.eventsOf(terminals: CardTerminals, recovery: PcscContextRecovery = inertRecovery()): List<PcscEvent> {
		val service = PcscMonitorService(
			recovery = recovery, terminalsProvider = { terminals }, scope = backgroundScope, callLimit = limit,
			pollTimeoutMillis = 10,
		)
		val events = mutableListOf<PcscEvent>()
		backgroundScope.launch { service.events.collect { events += it } }
		testScheduler.runCurrent()
		return events
	}

	/** Let the watcher take several turns, ten seconds of virtual time. */
	fun TestScope.letItWatch() {
		testScheduler.advanceTimeBy(10_000)
		testScheduler.runCurrent()
	}

	/**
	 * Let the watcher take turns until it has reported as many of [events] as there are in [expected], which a call that
	 * was let go needs a moment of real time for, and check that it reported those and nothing more. The check fails
	 * when they have not come after ten seconds: the timeout of a test only interrupts it, and a watcher that is stuck
	 * in the test's own thread would take that interrupt for itself.
	 */
	fun TestScope.shouldReport(events: List<PcscEvent>, vararg expected: PcscEvent) {
		val deadline = TimeSource.Monotonic.markNow() + 10.seconds
		while (events.size < expected.size && deadline.hasNotPassedNow()) {
			letItWatch()
			Thread.sleep(5)
		}
		letItWatch()
		events shouldBe expected.toList()
	}

	/** Run [block] and return what the monitor logged at WARN meanwhile. */
	suspend fun warningsLoggedDuring(block: suspend () -> Unit): List<ILoggingEvent> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.service") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			block()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }
	}

	listOf("opening", "listing").forEach { call ->
		test("currentReaders returns no readers when $call them hangs, and the readers once the service answers") {
			val shut = gate().apply { shut() }
			val terminals = stack(listOf(reader("Reader 0")), listing = if (call == "listing") shut else gate())
			val service = PcscMonitorService(
				recovery = inertRecovery(),
				terminalsProvider = {
					if (call == "opening") shut.pass()
					terminals
				},
				callLimit = limit,
			)

			measureTime { service.currentReaders().shouldBeEmpty() } shouldBeLessThan 5.seconds
			measureTime { service.currentReaders().shouldBeEmpty() } shouldBeLessThan 5.seconds

			shut.open()
			val answered = listOf(PcscReader("Reader 0", cardPresent = false, atrHex = null))
			val deadline = TimeSource.Monotonic.markNow() + 10.seconds
			while (service.currentReaders() != answered && deadline.hasNotPassedNow()) Thread.sleep(5)
			service.currentReaders() shouldBe answered
		}
	}

	test("currentReaders lists a card that does not answer without its ATR, and a reader that does not without a card") {
		val shut = gate().apply { shut() }
		val holdsCard = AtomicBoolean(true)
		val terminals = stack(
			listOf(
				reader("Hanging card", holdsCard, connection = shut),
				reader("Hanging reader", holdsCard, presence = shut),
				reader("Reader 2"),
			)
		)

		val readers = PcscMonitorService(
			recovery = inertRecovery(), terminalsProvider = { terminals }, callLimit = limit,
		).currentReaders()

		readers shouldBe listOf(
			PcscReader("Hanging card", cardPresent = true, atrHex = null),
			PcscReader("Hanging reader", cardPresent = false, atrHex = null),
			PcscReader("Reader 2", cardPresent = false, atrHex = null),
		)
	}

	test("subscribing returns at once although opening the readers hangs") {
		val opening = gate().apply { shut() }
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(
			recovery = inertRecovery(),
			terminalsProvider = {
				opening.pass()
				null
			},
			scope = scope,
			callLimit = 5.seconds,
		)

		measureTime { service.events } shouldBeLessThan 5.seconds

		opening.open()
		service.close()
	}

	test("a listing that hangs from the start reports the readers once the service answers") {
		runTest {
			val listing = gate().apply { shut() }
			val events = eventsOf(stack(listOf(reader("Reader 0")), listing))
			letItWatch()
			events.shouldBeEmpty()

			listing.open()

			shouldReport(events, PcscEvent.ReaderConnected("Reader 0"))
		}
	}

	test("a listing that hangs later reports no reader as gone, and what has changed once the service answers") {
		runTest {
			val listing = gate()
			val holdsCard = AtomicBoolean(false)
			val readers = CopyOnWriteArrayList(listOf(reader("Reader 0", holdsCard)))
			val later = reader("Reader 1")
			val events = eventsOf(stack(readers, listing))

			listing.shut()
			letItWatch()
			holdsCard.set(true)
			readers += later
			letItWatch()
			events.shouldBeEmpty()

			listing.open()

			shouldReport(
				events,
				PcscEvent.ReaderConnected("Reader 1"),
				PcscEvent.CardInserted(PcscReader("Reader 0", cardPresent = true, atrHex = null)),
			)
		}
	}

	test("changes are reported while the wait for one hangs, and after it returned") {
		runTest {
			val waiting = gate().apply { shut() }
			val holdsCard = AtomicBoolean(false)
			val events = eventsOf(stack(listOf(reader("Reader 0", holdsCard)), waiting = waiting))
			val inserted = PcscEvent.CardInserted(PcscReader("Reader 0", cardPresent = true, atrHex = null))
			val removed = PcscEvent.CardRemoved(PcscReader("Reader 0", cardPresent = false, atrHex = null))

			holdsCard.set(true)
			shouldReport(events, inserted)

			waiting.open()
			holdsCard.set(false)
			shouldReport(events, inserted, removed)
		}
	}

	test("a reader that no longer says whether it holds a card keeps it, and is reported once it tells") {
		runTest {
			val presence = gate()
			val holdsCard = AtomicBoolean(true)
			val events = eventsOf(stack(listOf(reader("Reader 0", holdsCard, presence), reader("Reader 1"))))

			presence.shut()
			holdsCard.set(false)
			letItWatch()
			events.shouldBeEmpty()

			presence.open()

			shouldReport(events, PcscEvent.CardRemoved(PcscReader("Reader 0", cardPresent = false, atrHex = null)))
		}
	}

	test("the check after a wait that reports no change takes a reader that does not answer as it was") {
		val presence = gate()
		val holdsCard = AtomicBoolean(true)
		val hanging = reader("Reader 0", holdsCard, presence)
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(hanging)
		every { terminals.waitForChange(any()) } answers {
			Thread.sleep(10)
			false
		}
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(
			recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope, callLimit = limit,
		)

		service.events
		verify(timeout = 5_000) { terminals.waitForChange(any()) }
		presence.shut()
		verify(atLeast = 10, timeout = 5_000) { terminals.waitForChange(any()) }
		val watcher = scope.coroutineContext.job.children.single()
		service.close()
		withTimeout(5.seconds) { watcher.join() }

		verify(exactly = 1) { hanging.connect("*") }
	}

	test("a context reset that hangs does not stop the watcher") {
		runTest {
			val reset = gate().apply { shut() }
			val stale = AtomicBoolean(true)
			val holdsCard = AtomicBoolean(false)
			val reader = reader("Reader 0", holdsCard)
			val terminals = mockk<CardTerminals>()
			every { terminals.list() } returns listOf(reader)
			every { terminals.waitForChange(any()) } answers {
				throw CardException(if (stale.get()) "SCARD_E_SERVICE_STOPPED" else "SCARD_E_NO_READERS_AVAILABLE")
			}
			val recovery = mockk<PcscContextRecovery>()
			every { recovery.isStaleContext(any()) } answers {
				firstArg<Throwable>().message == "SCARD_E_SERVICE_STOPPED"
			}
			every { recovery.causeChainContains(any(), any()) } answers { firstArg<Throwable>().message == secondArg() }
			every { recovery.resetContext() } answers {
				reset.pass()
				stale.set(false)
				true
			}
			val events = eventsOf(terminals, recovery)
			letItWatch()

			reset.open()
			holdsCard.set(true)

			shouldReport(events, PcscEvent.CardInserted(PcscReader("Reader 0", cardPresent = true, atrHex = null)))
		}
	}

	test("a service that does not answer is logged once at WARN, however long it hangs") {
		val warnings = warningsLoggedDuring {
			runTest {
				val listing = gate()
				val waiting = gate()
				eventsOf(stack(listOf(reader("Reader 0")), listing, waiting))

				waiting.shut()
				listing.shut()
				repeat(5) { letItWatch() }
			}
		}

		warnings shouldHaveSize 1
	}

	test("close ends a watcher whose wait hangs, once the wait is given up") {
		val waiting = gate().apply { shut() }
		val terminals = stack(emptyList(), waiting = waiting)
		val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		val service = PcscMonitorService(
			recovery = inertRecovery(), terminalsProvider = { terminals }, scope = scope, callLimit = limit,
			pollTimeoutMillis = 10,
		)
		service.events
		verify(timeout = 5_000) { terminals.waitForChange(any()) }
		val watcher = scope.coroutineContext.job.children.single()

		service.close()

		withTimeout(5.seconds) { watcher.join() }
	}
}) {

	/** What a mocked call to the PC/SC stack waits for: it passes while the gate is open, and hangs while it is shut. */
	class Gate {

		private val latch = AtomicReference(CountDownLatch(0))

		/** Let every call hang from now on, until [open]. */
		fun shut() = latch.set(CountDownLatch(1))

		/** Let the calls that hang, and all later ones, pass. */
		fun open() = latch.get().countDown()

		/** Return at once while the gate is open, and otherwise once it opens. */
		fun pass() = latch.get().await()
	}
}
