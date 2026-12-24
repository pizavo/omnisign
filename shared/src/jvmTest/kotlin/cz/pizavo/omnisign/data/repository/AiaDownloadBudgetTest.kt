package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Verifies what [AiaDownloadBudget] lets one operation download: how it counts time, addresses and
 * bytes, what it does with an address or a server it has met before, and that it warns once when a limit
 * is reached. The downloads are lambdas that move a [TestTimeSource] on, so nothing waits or connects.
 */
class AiaDownloadBudgetTest : FunSpec({

	val clock = TestTimeSource()
	val answer = byteArrayOf(1, 2, 3)
	val asked = mutableListOf<String>()
	val timesLeft = mutableListOf<Duration>()

	beforeTest {
		asked.clear()
		timesLeft.clear()
	}

	fun budget(
		maxTime: Duration = 10.seconds,
		maxAddresses: Int = 10,
		maxBytes: Int = 1_000,
	) = AiaDownloadBudget(maxTime, maxAddresses, maxBytes, clock)

	/** Download [url] from the server [server], which takes [takes] to answer with [body], or fails without one. */
	fun AiaDownloadBudget.fetch(
		url: String,
		server: String = SERVER,
		takes: Duration = Duration.ZERO,
		body: ByteArray? = answer,
	): ByteArray = download(url, server) { timeLeft ->
		asked += url
		timesLeft += timeLeft
		clock += takes
		body ?: throw DSSExternalResourceException("$url has no answer")
	}

	/** The error a download that [fetch] should not make fails with. */
	fun failureOf(fetch: () -> Unit): String = shouldThrow<DSSExternalResourceException> { fetch() }.message.orEmpty()

	/** The warnings [AiaDownloadBudget] logs while [block] runs. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(AiaDownloadBudget::class.java) as Logger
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
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("each download gets the time the ones before it have left") {
		val budget = budget(maxTime = 10.seconds)

		budget.fetch("a", takes = 3.seconds) shouldBe answer
		failureOf { budget.fetch("b", takes = 4.seconds, body = null) } shouldBe "b has no answer"
		budget.fetch("c", takes = 1.seconds)

		timesLeft shouldContainExactly listOf(10.seconds, 7.seconds, 3.seconds)
	}

	test("once the downloads have taken the time there is, no further address is asked") {
		val budget = budget(maxTime = 10.seconds)
		budget.fetch("a", takes = 6.seconds)
		failureOf { budget.fetch("b", takes = 4.seconds, body = null) }

		val refusal = failureOf { budget.fetch("c") }

		refusal shouldContain "Refused to download 'c'"
		refusal shouldContain "the downloads took 10s"
		asked shouldContainExactly listOf("a", "b")
	}

	test("the time an operation spends between its downloads does not count") {
		val budget = budget(maxTime = 10.seconds)
		budget.fetch("a", takes = 1.seconds)
		clock += 5.minutes

		budget.fetch("b") shouldBe answer

		timesLeft shouldContainExactly listOf(10.seconds, 9.seconds)
	}

	test("once as many addresses were asked as may be, whether they answered or not, no further one is asked") {
		val budget = budget(maxAddresses = 3)
		budget.fetch("a")
		failureOf { budget.fetch("b", body = null) }
		budget.fetch("c")

		failureOf { budget.fetch("d") } shouldContain "3 addresses were asked"
		asked shouldContainExactly listOf("a", "b", "c")
	}

	test("once the answers hold as many bytes as they may, no further address is asked") {
		val budget = budget(maxBytes = 5)
		budget.fetch("a")
		budget.fetch("b", body = byteArrayOf(4, 5))

		failureOf { budget.fetch("c") } shouldContain "the answers hold 5 bytes"
		asked shouldContainExactly listOf("a", "b")
	}

	test("an address that answered is not asked again, and its answer is there after a limit is reached too") {
		val budget = budget(maxAddresses = 1)

		repeat(3) { budget.fetch("a") shouldBe answer }
		failureOf { budget.fetch("b") } shouldContain "1 addresses were asked"
		budget.fetch("a") shouldBe answer

		asked shouldContainExactly listOf("a")
	}

	test("an address that failed is not asked again, and fails for the same reason") {
		val budget = budget()

		repeat(3) { failureOf { budget.fetch("a", body = null) } shouldBe "a has no answer" }

		asked shouldContainExactly listOf("a")
	}

	test("a server that did not answer is asked for no other address, which does not count as one") {
		val budget = budget(maxAddresses = 2)
		budget.fetch("$SERVER/a") shouldBe answer
		budget.unreachableServers.add(SERVER)

		repeat(3) {
			failureOf { budget.fetch("$SERVER/$it") } shouldBe
				"$SERVER is skipped, as it could not be reached or did not answer in time earlier in this operation"
		}

		budget.fetch("$SERVER/a") shouldBe answer
		budget.fetch("$OTHER_SERVER/b", server = OTHER_SERVER) shouldBe answer
		asked shouldContainExactly listOf("$SERVER/a", "$OTHER_SERVER/b")
	}

	test("the first download a limit refuses is warned of, without the address, and the others are not") {
		val budget = budget(maxAddresses = 1)

		warningsLoggedDuring { budget.fetch("http://ca.example/a") }.shouldBeEmpty()
		val warnings = warningsLoggedDuring {
			listOf("b", "c", "d").forEach { path -> failureOf { budget.fetch("http://ca.example/$path") } }
		}

		warnings shouldHaveSize 1
		warnings.single() shouldContain "1 addresses were asked, the limit for one operation"
		warnings.single() shouldContain "stays incomplete"
		warnings.single() shouldNotContain "ca.example"
	}

	test("another budget starts with nothing spent") {
		val spent = budget(maxTime = 1.milliseconds, maxAddresses = 1)
		spent.fetch("a", takes = 1.seconds)
		spent.unreachableServers.add(SERVER)

		budget(maxTime = 1.milliseconds, maxAddresses = 1).fetch("a") shouldBe answer
		asked shouldContainExactly listOf("a", "a")
	}

	test("by default an operation asks a hundred addresses, for sixty seconds and eight megabytes in all") {
		val many = AiaDownloadBudget(timeSource = clock)
		repeat(100) { many.fetch("$it") }
		failureOf { many.fetch("one more") } shouldContain "100 addresses were asked"

		val slow = AiaDownloadBudget(timeSource = clock)
		slow.fetch("slow", takes = 59_999.milliseconds)
		slow.fetch("last", takes = 1.milliseconds)
		failureOf { slow.fetch("late") } shouldContain "the downloads took 60s"

		val large = AiaDownloadBudget(timeSource = clock)
		repeat(8) { large.fetch("large $it", body = ByteArray(1024 * 1024)) }
		failureOf { large.fetch("larger") } shouldContain "the answers hold 8388608 bytes"
	}
}) {
	companion object {
		/** The server the downloads ask unless a test names another. */
		private const val SERVER = "http://ca.example:80"

		/** A second server. */
		private const val OTHER_SERVER = "http://other-ca.example:80"
	}
}
