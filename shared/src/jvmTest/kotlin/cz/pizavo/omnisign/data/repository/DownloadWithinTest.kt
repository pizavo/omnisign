package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.slf4j.MDC
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Verifies that [downloadWithin] passes on what a download returns or throws, and that it gives up on one that takes
 * too long, or whose caller is interrupted, by interrupting its thread and then ending its request.
 *
 * No download here waits for longer than [WAIT_LIMIT], so none is left behind when a test fails.
 */
class DownloadWithinTest : FunSpec({

	/** Waits as a download does that is given up on, unless it is interrupted. */
	fun waitForGood() = Thread.sleep(WAIT_LIMIT.inWholeMilliseconds)

	test("a download runs on a daemon thread of the given name, and its result is returned") {
		val thread = CompletableFuture<Thread>()

		downloadWithin(WAIT_LIMIT, NAME, { error("aborted") }) {
			thread.complete(Thread.currentThread())
			"answer"
		} shouldBe "answer"

		thread.join().name shouldBe NAME
		thread.join().isDaemon shouldBe true
	}

	test("what a download logs carries the caller's diagnostic context") {
		MDC.putCloseable("request-id", "4711").use {
			downloadWithin(WAIT_LIMIT, NAME, { error("aborted") }) { MDC.get("request-id") } shouldBe "4711"
		}

		downloadWithin(WAIT_LIMIT, NAME, { error("aborted") }) { MDC.get("request-id") }.shouldBeNull()
	}

	test("what a download throws is thrown on, a Java error too, and nothing is aborted") {
		listOf(IOException("connection reset"), NoClassDefFoundError("missing")).forEach { failure ->
			shouldThrowAny {
				downloadWithin(WAIT_LIMIT, NAME, { error("aborted") }) { throw failure }
			} shouldBeSameInstanceAs failure
		}
	}

	test("the thread of a download that takes too long is interrupted, and its request aborted once after that") {
		val thread = CompletableFuture<Thread>()
		val interruptedWhenAborted = CopyOnWriteArrayList<Boolean>()
		val aborted = CountDownLatch(1)

		shouldThrow<TimeoutException> {
			downloadWithin(
				100.milliseconds,
				NAME,
				{
					interruptedWhenAborted += thread.join().isInterrupted
					aborted.countDown()
				},
			) {
				thread.complete(Thread.currentThread())
				val end = TimeSource.Monotonic.markNow() + WAIT_LIMIT
				while (aborted.count > 0 && end.hasNotPassedNow()) Thread.onSpinWait()
			}
		}

		interruptedWhenAborted shouldContainExactly listOf(true)
	}

	test("a wait of the download ends when it is given up on") {
		val interrupted = CompletableFuture<Boolean>()

		shouldThrow<TimeoutException> {
			downloadWithin(100.milliseconds, NAME, {}) {
				interrupted.complete(runCatching { waitForGood() }.exceptionOrNull() is InterruptedException)
			}
		}

		interrupted.get(GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS) shouldBe true
	}

	test("an interrupted caller stops waiting at once, and the download is given up on") {
		val started = CountDownLatch(1)
		val aborts = AtomicInteger()
		val failure = CompletableFuture<Throwable?>()
		val caller = thread(isDaemon = true) {
			failure.complete(
				runCatching {
					downloadWithin(WAIT_LIMIT, NAME, { aborts.incrementAndGet() }) {
						started.countDown()
						waitForGood()
					}
				}.exceptionOrNull()
			)
		}
		started.await(GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS) shouldBe true

		caller.interrupt()

		failure.get(GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS).shouldBeInstanceOf<InterruptedException>()
		aborts.get() shouldBe 1
	}
}) {
	private companion object {
		/** The name of the threads. */
		const val NAME = "spec-download"

		/** How long a download waits that nothing ends, longer than any test waits for it. */
		val WAIT_LIMIT = 15.seconds

		/** How long a thread may take to start, to notice that it was interrupted, or to end. */
		val GRACE = 5.seconds
	}
}
