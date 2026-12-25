package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.config.DefaultTestConfig
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * Verifies that [PcscCalls] hands on what a call returns or throws, gives up on one that takes longer than its limit,
 * makes a call that hangs again only once it has returned or has hung for twice as long as before, and logs a stack
 * that does not answer once.
 *
 * The calls are functions of this spec that wait for a latch, so nothing reaches the smart-card stack. Each test ends
 * after ten seconds at the latest, and lets go of every thread it left waiting.
 */
class PcscCallsTest : FunSpec({

	defaultTestConfig = DefaultTestConfig(timeout = 10.seconds, blockingTest = true)

	val limit = 100.milliseconds
	val released = mutableListOf<CountDownLatch>()

	/** A latch that is released after the test, so that no thread waits for it longer. */
	fun latch() = CountDownLatch(1).also { released += it }

	afterEach {
		released.forEach { it.countDown() }
		released.clear()
	}

	/** Give up on the call [what] of these, which waits for [until]. */
	fun PcscCalls.hangs(what: String, until: CountDownLatch = latch(), made: AtomicInteger = AtomicInteger()) {
		shouldThrow<PcscNotAnsweringException> {
			within(what) {
				made.incrementAndGet()
				until.await()
			}
		}
	}

	/** Wait for at least [duration]. */
	fun pause(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

	/** Run [block] and return what [PcscCalls] logged meanwhile, down to DEBUG. */
	fun loggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logger = LoggerFactory.getLogger(PcscCalls::class.java.name) as Logger
		val previousLevel = logger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		logger.level = Level.DEBUG
		try {
			block()
		} finally {
			logger.level = previousLevel
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.toList()
	}

	test("a call that answers returns its result, from a daemon thread") {
		val calls = PcscCalls(limit = 5.seconds)

		calls.within("listing the readers") { Thread.currentThread().isDaemon } shouldBe true
		calls.anyHanging shouldBe false
	}

	listOf(IllegalStateException("no readers"), NoClassDefFoundError("PCSC")).forEach { failure ->
		test("a call that ends with ${failure::class.simpleName} throws it as it is") {
			shouldThrow<Throwable> {
				PcscCalls(limit = 5.seconds).within<Unit>("listing the readers") { throw failure }
			} shouldBeSameInstanceAs failure
		}
	}

	test("a call that hangs is given up after the limit, and the others go on") {
		val calls = PcscCalls(limit)

		val taken = measureTime { calls.hangs("listing the readers") }

		taken shouldBeGreaterThanOrEqualTo limit
		taken shouldBeLessThan 5.seconds
		calls.anyHanging shouldBe true
		calls.within("opening the readers") { 3 } shouldBe 3
	}

	test("a call that waits by itself has that time on top of the limit") {
		PcscCalls(limit).within("waiting for a card", waiting = 5.seconds) {
			pause(limit * 3)
			"changed"
		} shouldBe "changed"
	}

	test("a call that hangs is not made again before it has returned, and is made at once after that") {
		val calls = PcscCalls(limit = 1.seconds)
		val until = latch()
		val made = AtomicInteger()
		calls.hangs("listing the readers", until, made)

		measureTime { calls.hangs("listing the readers", until, made) } shouldBeLessThan 1.seconds
		made.get() shouldBe 1

		until.countDown()
		while (calls.anyHanging) pause(5.milliseconds)
		calls.within("listing the readers") { made.incrementAndGet() } shouldBe 2
	}

	test("a call that never returns is made again after twice the limit, and then after twice as long each time") {
		val calls = PcscCalls(limit)
		val made = AtomicInteger()
		val pauses = List(3) {
			calls.hangs("listing the readers", made = made)
			val before = made.get()
			measureTime {
				while (made.get() == before) {
					pause(5.milliseconds)
					calls.hangs("listing the readers", made = made)
				}
			}
		}

		pauses[0] shouldBeGreaterThanOrEqualTo limit * 2
		pauses[1] shouldBeGreaterThanOrEqualTo limit * 4
		pauses[2] shouldBeGreaterThanOrEqualTo limit * 8
		made.get() shouldBe 4
	}

	test("a call that returned late does not make the next pause longer") {
		val calls = PcscCalls(limit)
		repeat(3) {
			val until = latch()
			calls.hangs("listing the readers", until)
			until.countDown()
			while (calls.anyHanging) pause(5.milliseconds)
		}
		val made = AtomicInteger()
		calls.hangs("listing the readers", made = made)

		measureTime {
			while (made.get() == 1) {
				pause(5.milliseconds)
				calls.hangs("listing the readers", made = made)
			}
		} shouldBeLessThan limit * 14
	}

	test("a stack that does not answer is logged once at WARN, whichever calls hang, and again when it stops later") {
		val calls = PcscCalls(limit * 2)
		val until = latch()
		val events = loggedDuring {
			calls.hangs("listing the readers", until)
			calls.hangs("listing the readers", until)
			pause(limit * 13)
			calls.hangs("opening the readers", until)
			until.countDown()
			while (calls.anyHanging) pause(5.milliseconds)
			calls.hangs("waiting for a card")
		}

		events.map { it.level } shouldBe listOf(Level.WARN, Level.DEBUG, Level.DEBUG)
		events.first().formattedMessage shouldContain "listing the readers took longer than 200ms"

		val again = PcscCalls(limit)
		val once = latch()
		val later = loggedDuring {
			again.hangs("listing the readers", once)
			once.countDown()
			val since = TimeSource.Monotonic.markNow()
			while (again.anyHanging || since.elapsedNow() < limit * 7) pause(5.milliseconds)
			again.hangs("listing the readers")
		}
		later.map { it.level } shouldBe listOf(Level.WARN, Level.WARN)
	}
})
