package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies how [DocumentWork] adds up the computing time of one operation and when it refuses to go on, with a
 * clock that the spec sets.
 */
class DocumentWorkTest : FunSpec({

	/** The work of an operation that may take ten seconds, measured with [clock]. */
	fun work(clock: () -> Duration) = DocumentWork(DocumentWorkLimits(10.seconds), clock)

	/** What [block] ends with on a thread of its own, for a [block] that a fault could keep from ending. */
	fun outcomeOf(block: () -> Unit): Throwable? {
		val outcome = AtomicReference<Result<Unit>>()
		thread(isDaemon = true) { outcome.set(runCatching(block)) }.join(20_000)
		return checkNotNull(outcome.get()) { "The block did not end." }.exceptionOrNull()
	}

	test("an operation below the limit returns what it made") {
		val clock = WorkClock(5.seconds)

		work(clock).run {
			clock.time += 10.seconds - 1.nanoseconds
			DocumentWork.current()!!.check()
			"report"
		} shouldBe "report"
	}

	test("the check at the limit ends the operation and names the limit") {
		val clock = WorkClock(5.seconds)

		val refusal = shouldThrow<DocumentTooCostlyError> {
			work(clock).run {
				clock.time += 10.seconds
				DocumentWork.current()!!.check()
			}
		}

		refusal.message shouldContain "10s"
	}

	test("the parts of an operation add up, and what happens between them does not count") {
		val clock = WorkClock()
		val work = work(clock)

		work.run { clock.time += 6.seconds }
		clock.time += 100.seconds
		work.run {
			clock.time += 4.seconds - 1.nanoseconds
			work.check()
		}
		clock.time += 100.seconds
		shouldThrow<DocumentTooCostlyError> {
			work.run {
				clock.time += 1.nanoseconds
				work.check()
			}
		}
	}

	test("what an operation computes counts on every thread that runs a part of it, and nothing else those do") {
		val times = ThreadLocal.withInitial { Duration.ZERO }

		/** Let the current thread use [time], as its own clock shows it. */
		fun compute(time: Duration) = times.set(times.get() + time)

		Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { other ->
			val work = work { times.get() }
			val refusal = shouldThrow<DocumentTooCostlyError> {
				work.during {
					compute(3.seconds)
					withContext(other) { compute(4.seconds) }
					other.executor.execute { compute(100.seconds) }
					withContext(other) { DocumentWork.current() shouldBeSameInstanceAs work }
					compute(3.seconds - 1.nanoseconds)
					work.check()
					compute(1.nanoseconds)
					work.check()
				}
			}

			refusal.message shouldContain "10s"
			compute(100.seconds)
			withContext(other) { DocumentWork.current().shouldBeNull() }
		}
	}

	test("the work that enters a thread twice counts its time once") {
		val clock = WorkClock()
		val work = work(clock)

		work.during {
			work.during { clock.time += 6.seconds }
			clock.time += 4.seconds - 1.nanoseconds
			work.check()
			withContext(CoroutineName("the same thread")) { work.check() }
		}
		shouldThrow<DocumentTooCostlyError> {
			work.during {
				clock.time += 1.nanoseconds
				work.check()
			}
		}
	}

	test("a refusal that something on the way swallowed ends the operation all the same") {
		val clock = WorkClock()
		val work = work(clock)
		var first: Throwable? = null

		val last = shouldThrow<DocumentTooCostlyError> {
			work.run {
				clock.time += 10.seconds
				first = runCatching { work.check() }.exceptionOrNull()
				"report without the rest"
			}
		}

		last shouldBeSameInstanceAs first
	}

	test("a time that goes back does not lift a refusal") {
		val clock = WorkClock()
		val work = work(clock)

		shouldThrow<DocumentTooCostlyError> {
			work.run {
				clock.time += 10.seconds
				runCatching { work.check() }
				clock.time = Duration.ZERO
				shouldThrow<DocumentTooCostlyError> { work.check() }
			}
		}
	}

	test("an error of the operation itself passes, and its time counts") {
		val clock = WorkClock()
		val work = work(clock)
		val failure = IllegalStateException("broken")

		shouldThrow<IllegalStateException> {
			work.run {
				clock.time += 10.seconds
				throw failure
			}
		} shouldBeSameInstanceAs failure
		shouldThrow<DocumentTooCostlyError> { work.run { work.check() } }
	}

	test("a step that would end past the limit is refused before it starts") {
		val clock = WorkClock()
		val work = work(clock)

		shouldThrow<DocumentTooCostlyError> {
			work.run {
				clock.time += 4.seconds
				work.check(ahead = 6.seconds - 1.nanoseconds)
				work.check(ahead = 6.seconds)
			}
		}
	}

	test("the time to compare things with each other grows with the square of their number") {
		val work = work(WorkClock())

		work.run { work.checkBeforeComparing(count = 9_999, characters = 0, nanosecondsEach = 100.0) }
		shouldThrow<DocumentTooCostlyError> {
			work.run { work.checkBeforeComparing(count = 10_000, characters = 0, nanosecondsEach = 100.0) }
		}
	}

	test("the time to compare things by name grows with their number and the length of the names") {
		val work = work(WorkClock())

		work.run { work.checkBeforeComparing(count = 1_000, characters = 99_000_000, nanosecondsEach = 1.0) }
		shouldThrow<DocumentTooCostlyError> {
			work.run { work.checkBeforeComparing(count = 1_000, characters = 100_000_000, nanosecondsEach = 1.0) }
		}
	}

	test("what DSS will do with each object it reads counts together, and with the time taken so far") {
		val name = DERUTF8String("a" + "\u0301".repeat(10_000)).encoded
		val clock = WorkClock()
		val work = work(clock)

		shouldThrow<DocumentTooCostlyError> {
			work.run {
				clock.time += 7.seconds - 1.nanoseconds
				repeat(3) { work.checkBeforeReading(name) }
				clock.time += 1.nanoseconds
				work.check()
				work.checkBeforeReading(byteArrayOf())
			}
		}.message shouldContain "10s"
	}

	test("an object written as text counts like one in binary") {
		val name = DERUTF8String("a" + "\u0301".repeat(40_000)).encoded
		val text = "-----BEGIN X509 CRL-----\n${Base64.Mime.encode(name)}\n-----END X509 CRL-----\n".toByteArray()

		listOf(name, text).forEach { encoded ->
			val work = work(WorkClock())
			shouldThrow<DocumentTooCostlyError> { work.run { work.checkBeforeReading(encoded) } }
		}
		val work = work(WorkClock())
		work.run { work.checkBeforeReading("-- no object --".toByteArray()) }
	}

	test("one small step in 256 looks at the clock") {
		val clock = WorkClock()
		val work = work(clock)
		var steps = 0
		var reads = 0

		shouldThrow<DocumentTooCostlyError> {
			work.run {
				clock.time += 10.seconds
				val before = clock.reads
				repeat(255) { work.step().also { steps++ } }
				reads = clock.reads - before
				work.step()
				steps++
			}
		}

		steps shouldBe 255
		reads shouldBe 0
	}

	test("the current work is the innermost that runs on this thread") {
		val outer = work(WorkClock())
		val inner = work(WorkClock())

		DocumentWork.current().shouldBeNull()
		outer.run {
			DocumentWork.current() shouldBeSameInstanceAs outer
			inner.run { DocumentWork.current() shouldBeSameInstanceAs inner }
			runCatching { inner.run { error("broken") } }
			DocumentWork.current() shouldBeSameInstanceAs outer
			var elsewhere: DocumentWork? = outer
			thread { elsewhere = DocumentWork.current() }.join()
			elsewhere.shouldBeNull()
		}
		DocumentWork.current().shouldBeNull()
	}

	test("keys are read through the limits, also after another provider was created") {
		val key = CostlyKeys().rsa(exponentBits = 257)
		BouncyCastleProvider()

		work(WorkClock()).run { BouncyCastleProvider.getPublicKey(key) }.shouldBeInstanceOf<UnusableKey>()
	}

	test("without a clock of its own it measures what the thread computes") {
		val work = DocumentWork(DocumentWorkLimits(50.milliseconds))

		(outcomeOf { work.run { while (true) work.check() } } is DocumentTooCostlyError) shouldBe true
	}

	test("a wait does not count") {
		val work = DocumentWork(DocumentWorkLimits(1.seconds))

		outcomeOf {
			work.run {
				Thread.sleep(1_500)
				work.check()
			}
		}.shouldBeNull()
	}
})
