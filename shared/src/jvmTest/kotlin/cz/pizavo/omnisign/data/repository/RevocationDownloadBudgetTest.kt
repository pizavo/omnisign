package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Verifies what a [RevocationDownloadBudget] lets one operation fetch: what is answered from memory, what is not
 * asked again after it failed, where the limits lie, and what the user is told when one is reached.
 *
 * Nothing is downloaded, and the time is one the tests set, but for the test of a request that is given up on while
 * it runs.
 */
class RevocationDownloadBudgetTest : FunSpec({

	val time = TestTimeSource()
	val list = "http://ca.example/list.crl"

	/** A budget with these limits, by default ones that no test reaches. */
	fun budget(maxTime: Duration = 60.minutes, maxRequests: Int = 1_000, maxBytes: Long = 1_000_000) =
		RevocationDownloadBudget(RevocationDownloadLimits(maxTime, maxRequests, maxBytes), time)

	/** The warnings the budget logs while [block] runs. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.repository.RevocationDownloadBudget") as Logger
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		logger.addAppender(appender)
		try {
			block()
		} finally {
			logger.detachAppender(appender)
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	/** Fetch [url] and expect the request to fail before it is sent, with an error that names [reason]. */
	fun RevocationDownloadBudget.refuses(url: String, content: ByteArray? = null, reason: String) {
		shouldThrow<DSSExternalResourceException> { fetch(url, content) { error("$url was asked") } }
			.message shouldContain reason
	}

	/** Fetch [url] from a server that does not answer in time. */
	fun RevocationDownloadBudget.timesOut(url: String) {
		shouldThrow<DSSExternalResourceException> {
			fetch(url) { throw DSSExternalResourceException("no answer", SocketTimeoutException("Read timed out")) }
		}
	}

	val limited = listOf(LocalizableText.of(MessageKey.WARNING_REVOCATION_DOWNLOADS_LIMITED))

	test("an address is asked once, and its answer serves every later request for it") {
		val budget = budget()
		val answer = byteArrayOf(1, 2, 3)

		budget.fetch(list) { answer } shouldBeSameInstanceAs answer

		budget.fetch(list) { error("asked again") } shouldBeSameInstanceAs answer
	}

	test("requests with another content are other requests") {
		val budget = budget()
		val responder = "http://ca.example/ocsp"

		budget.fetch(responder, byteArrayOf(1)) { byteArrayOf(11) } shouldBe byteArrayOf(11)
		budget.fetch(responder, byteArrayOf(2)) { byteArrayOf(22) } shouldBe byteArrayOf(22)
		budget.fetch(responder) { byteArrayOf(33) } shouldBe byteArrayOf(33)

		budget.fetch(responder, byteArrayOf(1)) { error("asked again") } shouldBe byteArrayOf(11)
	}

	test("after a timestamp an address is asked again") {
		val budget = budget()
		budget.fetch(list) { byteArrayOf(1) }

		budget.forgetAnswers()

		budget.fetch(list) { byteArrayOf(2) } shouldBe byteArrayOf(2)
	}

	test("a request that failed is sent once more, and no third time, not even after a timestamp") {
		val budget = budget()
		repeat(2) {
			shouldThrow<IOException> { budget.fetch(list) { throw IOException("not found") } }
				.message shouldBe "not found"
		}
		budget.forgetAnswers()

		budget.refuses(list, reason = "failed 2 times")

		budget.fetch("http://ca.example/other.crl") { byteArrayOf(1) } shouldBe byteArrayOf(1)
		budget.warnings().shouldBeEmpty()
	}

	test("a server that let two requests in a row time out is not asked for anything else") {
		val budget = budget()
		budget.timesOut("http://slow.example:8080/first")
		budget.timesOut("HTTP://SLOW.example:8080/second?serial=1")

		budget.refuses(
			"http://slow.example:8080/third",
			reason = "2 requests to http://slow.example:8080 got no answer in time",
		)

		budget.fetch("http://slow.example/on-another-port") { byteArrayOf(1) } shouldBe byteArrayOf(1)
		budget.warnings().shouldBeEmpty()
	}

	test("an answer in between lets a slow server be asked again, and another failure does not count") {
		val budget = budget()
		budget.timesOut("http://slow.example/1")
		budget.fetch("http://slow.example/2") { byteArrayOf(2) }
		budget.timesOut("http://slow.example/3")
		repeat(3) { attempt ->
			shouldThrow<IOException> {
				budget.fetch("http://slow.example/404/$attempt") { throw IOException("not found") }
			}
		}

		budget.fetch("http://slow.example/4") { byteArrayOf(4) } shouldBe byteArrayOf(4)
	}

	test("no more requests are sent than the limit, and an answer from memory is none") {
		val budget = budget(maxRequests = 2)
		budget.fetch("http://ca.example/1") { byteArrayOf(1) }
		budget.fetch("http://ca.example/1") { error("asked again") }
		shouldThrow<IOException> { budget.fetch("http://ca.example/2") { throw IOException("not found") } }
		budget.warnings().shouldBeEmpty()

		budget.refuses("http://ca.example/3", reason = "2 requests were sent")

		budget.fetch("http://ca.example/1") { error("asked again") } shouldBe byteArrayOf(1)
		budget.warnings() shouldBe limited
	}

	test("no request is sent once the requests have taken the time, however long the operation took besides") {
		val budget = budget(maxTime = 10.seconds)
		budget.fetch("http://ca.example/1") { byteArrayOf(1).also { time += 4.seconds } }
		time += 60.minutes
		shouldThrow<IOException> {
			budget.fetch("http://ca.example/2") {
				time += 5_999.milliseconds
				throw IOException("not found")
			}
		}
		budget.fetch("http://ca.example/3") { byteArrayOf(3).also { time += 1.milliseconds } }

		budget.refuses("http://ca.example/4", reason = "the requests took 10s")
		budget.warnings() shouldBe limited
	}

	test("no request is sent once the answers hold the size, those that were forgotten too") {
		val budget = budget(maxBytes = 100)
		budget.fetch("http://ca.example/1") { ByteArray(60) }
		budget.forgetAnswers()
		budget.fetch("http://ca.example/2") { ByteArray(39) }
		budget.fetch("http://ca.example/3") { ByteArray(1) }

		budget.refuses("http://ca.example/4", reason = "the answers hold 100 bytes")
		budget.warnings() shouldBe limited
	}

	test("an answer within the limits is read to its end and counted once") {
		val budget = budget(maxBytes = 100_001)
		val body = ByteArray(50_000) { it.toByte() }
		var aborted = false

		listOf("http://ca.example/1", "http://ca.example/2").forEach { url ->
			budget.fetch(url) { budget.read(ByteArrayInputStream(body)) { aborted = true } } shouldBe body
		}

		aborted shouldBe false
		budget.fetch("http://ca.example/3") { byteArrayOf(3) } shouldBe byteArrayOf(3)
		budget.refuses("http://ca.example/4", reason = "the answers hold 100001 bytes")
	}

	test("what was read of an answer that broke off counts, too") {
		val budget = budget(maxBytes = 100)

		shouldThrow<IOException> {
			budget.fetch("http://ca.example/1") {
				budget.read(ByteArrayInputStream(ByteArray(99)))
				throw IOException("connection reset")
			}
		}
		budget.fetch("http://ca.example/other") { byteArrayOf(1) }

		budget.refuses("http://ca.example/2", reason = "the answers hold 100 bytes")
	}

	test("an answer without an end is cut off where it breaks the size, counting the answers before it") {
		val budget = budget(maxBytes = 100_000)
		budget.fetch("http://ca.example/1") { ByteArray(60_000) }
		val endless = EndlessStream()
		var readWhenAborted = -1

		shouldThrow<DSSExternalResourceException> {
			budget.fetch("http://ca.example/2") { budget.read(endless) { readWhenAborted = endless.read } }
		}.message shouldContain "the answers hold 100000 bytes"

		readWhenAborted shouldBe endless.read
		endless.read shouldBeLessThan 50_000
		budget.warnings() shouldBe limited
		budget.refuses("http://ca.example/2", reason = "the answers hold 100000 bytes")
	}

	test("an answer that does not come to an end is cut off when the time is over, counting the requests before it") {
		val budget = budget(maxTime = 10.seconds)
		budget.fetch("http://ca.example/1") { byteArrayOf(1).also { time += 7.seconds } }
		var reads = 0
		val dripping = object : InputStream() {
			override fun read(): Int = error("read in chunks")

			override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
				reads++
				time += 1.seconds
				return 1
			}
		}

		shouldThrow<DSSExternalResourceException> {
			budget.fetch("http://ca.example/2") { budget.read(dripping) }
		}.message shouldContain "the requests took 10s"

		reads shouldBe 3
		budget.warnings() shouldBe limited
	}

	test("a request that does not come to an end is given up on when the time is over, whatever it waits for") {
		val budget = RevocationDownloadBudget(RevocationDownloadLimits(1.seconds, maxRequests = 10, maxBytes = 100))
		val aborts = AtomicInteger()

		val warnings = warningsLoggedDuring {
			shouldThrow<DSSExternalResourceException> {
				budget.fetch(list, abort = { aborts.incrementAndGet() }) {
					Thread.sleep(WAIT_LIMIT.inWholeMilliseconds)
					byteArrayOf(1)
				}
			}.message shouldBe
				"Refused to wait any longer for '$list': the requests took 1s, the limit for one operation"
			budget.refuses("http://ca.example/other.crl", reason = "the requests took 1s")
		}

		aborts.get() shouldBe 1
		warnings shouldHaveSize 1
		budget.warnings() shouldBe limited
	}

	test("an operation that is cancelled gives up on its request, which no limit is blamed for") {
		val budget = budget()
		val started = CountDownLatch(1)
		val aborts = AtomicInteger()
		val outcome = CompletableFuture<Pair<Throwable?, Boolean>>()
		val operation = thread(isDaemon = true) {
			val failure = runCatching {
				budget.fetch(list, abort = { aborts.incrementAndGet() }) {
					started.countDown()
					Thread.sleep(WAIT_LIMIT.inWholeMilliseconds)
					byteArrayOf(1)
				}
			}.exceptionOrNull()
			outcome.complete(failure to Thread.currentThread().isInterrupted)
		}
		started.await(GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS) shouldBe true

		operation.interrupt()

		val (failure, stillInterrupted) = outcome.get(GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS)
		failure.shouldBeInstanceOf<DSSExternalResourceException>().message shouldBe
			"Unable to fetch '$list': the operation was cancelled"
		stillInterrupted shouldBe true
		aborts.get() shouldBe 1
		budget.warnings().shouldBeEmpty()
	}

	test("the body of an answer that nobody needs counts for the size, and is cut off where it breaks it") {
		val budget = budget(maxBytes = 100_000)
		shouldThrow<IOException> {
			budget.fetch("http://ca.example/1") {
				budget.skip(ByteArrayInputStream(ByteArray(60_000)))
				throw IOException("not found")
			}
		}.message shouldBe "not found"
		val endless = EndlessStream()
		var readWhenClosed = -1

		shouldThrow<DSSExternalResourceException> {
			budget.fetch("http://ca.example/2") {
				budget.skip(endless) { readWhenClosed = endless.read }
				byteArrayOf(2)
			}
		}.message shouldBe
			"Refused to read the rest of an answer: the answers hold 100000 bytes, the limit for one operation"

		readWhenClosed shouldBe endless.read
		endless.read shouldBeLessThan 50_000
		budget.warnings() shouldBe limited
	}

	test("a body that breaks off closes the connection before the error is passed on, and no limit is blamed") {
		val budget = budget()
		val broken = object : InputStream() {
			override fun read(): Int = throw IOException("connection reset")
		}
		val reads = listOf<(() -> Unit) -> Any>({ budget.read(broken, it) }, { budget.skip(broken, it) })

		reads.forEach { read ->
			var closed = false
			shouldThrow<IOException> { read { closed = true } }.message shouldBe "connection reset"
			closed shouldBe true
		}

		budget.warnings().shouldBeEmpty()
	}

	test("the log names the limit once, whatever is refused after it") {
		val budget = budget(maxRequests = 0)

		val warnings = warningsLoggedDuring {
			budget.refuses("http://ca.example/1", reason = "'http://ca.example/1'")
			budget.refuses("http://ca.example/2", reason = "0 requests were sent")
			budget.refuses("http://ca.example/3", reason = "0 requests were sent")
		}

		warnings shouldHaveSize 1
		warnings.single() shouldContain "0 requests were sent, the limit for one operation"
	}

	test("the limits for documents that anyone may send are the tighter ones, with room for a large contract") {
		val own = RevocationDownloadLimits.FOR_OWN_DOCUMENTS
		val anyones = RevocationDownloadLimits.FOR_ANYONES_DOCUMENTS

		anyones.maxTime shouldBeLessThan own.maxTime
		anyones.maxRequests shouldBeLessThan own.maxRequests
		anyones.maxBytes shouldBeLessThan own.maxBytes

		val budget = RevocationDownloadBudget(anyones, time)
		val asked = mutableListOf<Int>()
		repeat(LARGE_CONTRACT_REQUESTS) { certificate ->
			budget.fetch("http://ca.example/ocsp", byteArrayOf(certificate.toByte())) {
				asked += certificate
				time += 2.9.seconds
				ByteArray(5_000)
			}
		}
		asked shouldContainExactly List(LARGE_CONTRACT_REQUESTS) { it }
		budget.warnings().shouldBeEmpty()
	}
}) {
	/** An answer that never ends, and how much of it was [read]. */
	private class EndlessStream : InputStream() {
		var read = 0
			private set

		override fun read(): Int = 0.also { read++ }

		override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length.also { read += it }
	}

	private companion object {
		/** The requests of a contract with forty signatures and yearly archive timestamps, as the limits count it. */
		const val LARGE_CONTRACT_REQUESTS = 100

		/** How long a request waits that nothing ends, longer than any test waits for it. */
		val WAIT_LIMIT = 15.seconds

		/** How long a thread may take to start or to notice that it was interrupted. */
		val GRACE = 5.seconds
	}
}
