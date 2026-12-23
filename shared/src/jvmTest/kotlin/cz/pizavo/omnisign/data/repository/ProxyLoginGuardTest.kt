package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.ProxyLoginAdmission.DOUBTFUL
import cz.pizavo.omnisign.data.repository.ProxyLoginAdmission.GRANTED
import cz.pizavo.omnisign.data.repository.ProxyLoginAdmission.PAUSED
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Verifies that a [ProxyLoginGuard] withholds a login for 15 minutes after its proxy refused it, warns
 * once, lets it recover, and lets one request at a time try a login that has not been proven. The time
 * is a [TestTimeSource] each test sets; only the wait for another request's outcome takes real time.
 */
class ProxyLoginGuardTest : FunSpec({

	val login = ProxyLogin("proxy.example", 3128, "CORP\\alice", Sensitive("old-secret"))

	/** Run [block] and return the warnings [ProxyLoginGuard] logged meanwhile. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(ProxyLoginGuard::class.java) as Logger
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

	/** Ask [guard] for [login] on another thread, as another request does, or for one whose answer [mayBeRelayed]. */
	fun askElsewhere(guard: ProxyLoginGuard, mayBeRelayed: Boolean = false): CompletableFuture<ProxyLoginAdmission> =
		CompletableFuture<ProxyLoginAdmission>().also { answer ->
			thread(isDaemon = true) {
				runCatching { guard.admit(login, mayBeRelayed) }
					.onSuccess(answer::complete)
					.onFailure(answer::completeExceptionally)
			}
		}

	/** Expect [answer] to be still waiting. */
	fun shouldBeWaiting(answer: CompletableFuture<ProxyLoginAdmission>) {
		shouldThrow<TimeoutException> { answer.get(200, TimeUnit.MILLISECONDS) }
	}

	test("a refused login is withheld for 15 minutes and then sent again") {
		val time = TestTimeSource()
		val guard = ProxyLoginGuard(time)

		guard.admit(login) shouldBe GRANTED
		guard.refused(login)

		guard.admit(login) shouldBe PAUSED
		time += 15.minutes - 1.seconds
		guard.admit(login) shouldBe PAUSED
		time += 1.seconds
		guard.admit(login) shouldBe GRANTED
	}

	test("a login that worked before and is refused once recovers after the pause") {
		val time = TestTimeSource()
		val guard = ProxyLoginGuard(time)
		guard.admit(login)
		guard.accepted(login)
		guard.admit(login)

		guard.refused(login)

		guard.admit(login) shouldBe PAUSED
		time += 15.minutes
		guard.admit(login) shouldBe GRANTED
		guard.accepted(login)
		guard.admit(login) shouldBe GRANTED
	}

	test("another password, username, host or port is another login and is sent at once") {
		val guard = ProxyLoginGuard(TestTimeSource())
		guard.admit(login)
		guard.refused(login)

		listOf(
			login.copy(password = Sensitive("new-secret")),
			login.copy(username = "CORP\\bob"),
			login.copy(host = "other.example"),
			login.copy(port = 8080),
		).map { guard.admit(it) } shouldBe List(4) { GRANTED }
		guard.admit(login) shouldBe PAUSED
	}

	test("a refusal is warned about once, until the proxy has taken the login again") {
		val time = TestTimeSource()
		val guard = ProxyLoginGuard(time)

		/** Send the login once the pause is over, and have it refused. */
		fun refuseAgain() {
			time += 15.minutes
			guard.admit(login)
			guard.refused(login)
		}

		warningsLoggedDuring { refuseAgain() }.size shouldBe 1
		warningsLoggedDuring { refuseAgain() }.shouldBeEmpty()

		time += 15.minutes
		guard.admit(login)
		guard.accepted(login)
		warningsLoggedDuring { refuseAgain() }.size shouldBe 1
	}

	test("the warning names the proxy, the username and what to do in each app, and never the password") {
		val guard = ProxyLoginGuard(TestTimeSource())

		val warning = warningsLoggedDuring {
			guard.admit(login)
			guard.refused(login)
		}.single()

		warning shouldContain "The proxy proxy.example:3128 refused the username and password of 'CORP\\alice'"
		warning shouldContain "not sent again for 15 minutes"
		warning shouldContain "Settings → Network → Proxy"
		warning shouldContain "omnisign config set --proxy-password -"
		warning shouldContain "OMNISIGN_PROXY_PASSWORD"
		warning shouldNotContain "old-secret"
	}

	test("a request that asks while another tries the login waits, and is not let through when it is refused") {
		val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
		guard.admit(login) shouldBe GRANTED
		val second = askElsewhere(guard)
		shouldBeWaiting(second)

		guard.refused(login)

		second.get(10, TimeUnit.SECONDS) shouldBe PAUSED
	}

	test("a request that waits goes on once the login is taken, and so does every one in the next minute") {
		val time = TestTimeSource()
		val guard = ProxyLoginGuard(time, patience = 1.hours)
		guard.admit(login)
		val second = askElsewhere(guard)
		shouldBeWaiting(second)

		guard.accepted(login)

		second.get(10, TimeUnit.SECONDS) shouldBe GRANTED
		time += 59.seconds
		askElsewhere(guard).get(10, TimeUnit.SECONDS) shouldBe GRANTED
		time += 1.seconds
		shouldBeWaiting(askElsewhere(guard))
	}

	test("a request that waits tries the login itself when the first got no verdict, and the next one waits for it") {
		val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
		guard.admit(login)
		val waiting = listOf(askElsewhere(guard), askElsewhere(guard))
		waiting.forEach(::shouldBeWaiting)

		guard.undecided(login)

		CompletableFuture.anyOf(*waiting.toTypedArray()).get(10, TimeUnit.SECONDS) shouldBe GRANTED
		shouldBeWaiting(waiting.single { !it.isDone })
	}

	test("while the first trial has no outcome, one waiting request goes on each time the patience has passed") {
		val time = TestTimeSource()
		val guard = ProxyLoginGuard(time, patience = 5.seconds)
		guard.admit(login) shouldBe GRANTED
		val waiting = List(7) { askElsewhere(guard) }
		waiting.forEach(::shouldBeWaiting)

		time += 4.seconds
		waiting.forEach(::shouldBeWaiting)
		time += 1.seconds
		CompletableFuture.anyOf(*waiting.toTypedArray()).get(10, TimeUnit.SECONDS) shouldBe GRANTED
		time += 4.seconds
		waiting.filter { !it.isDone }.also { it.size shouldBe 6 }.forEach(::shouldBeWaiting)

		guard.refused(login)

		waiting.map { it.get(10, TimeUnit.SECONDS) }.groupingBy { it }.eachCount() shouldBe
				mapOf(GRANTED to 1, PAUSED to 6)
	}

	test("a login taken by a request that was sent before the refusal does not end the pause") {
		val guard = ProxyLoginGuard(TestTimeSource(), patience = Duration.ZERO)
		guard.admit(login)
		guard.admit(login)

		guard.refused(login)
		guard.accepted(login)

		guard.admit(login) shouldBe PAUSED
	}

	test("a request interrupted while it waits, or before, does not get the login and stays interrupted") {
		listOf(false, true).forEach { beforehand ->
			withClue("interrupted beforehand: $beforehand") {
				val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
				if (!beforehand) guard.admit(login)
				val outcome = CompletableFuture<Pair<Result<ProxyLoginAdmission>, Boolean>>()
				val waiter = thread(isDaemon = true) {
					if (beforehand) Thread.currentThread().interrupt()
					val answer = runCatching { guard.admit(login) }
					outcome.complete(answer to Thread.currentThread().isInterrupted)
				}
				if (!beforehand) {
					shouldThrow<TimeoutException> { outcome.get(200, TimeUnit.MILLISECONDS) }
					waiter.interrupt()
				}

				val (answer, interrupted) = outcome.get(10, TimeUnit.SECONDS)

				answer.exceptionOrNull().shouldBeInstanceOf<InterruptedIOException>()
				interrupted shouldBe true
				if (!beforehand) guard.undecided(login)
				askElsewhere(guard).get(10, TimeUnit.SECONDS) shouldBe GRANTED
			}
		}
	}

	test("a request cancelled while it waits does not get the login") {
		val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
		guard.admit(login)
		val cancelled = AtomicBoolean(false)
		val answer = CompletableFuture<Result<ProxyLoginAdmission>>()
		thread(isDaemon = true) { answer.complete(runCatching { guard.admit(login, isAborted = cancelled::get) }) }
		shouldThrow<TimeoutException> { answer.get(200, TimeUnit.MILLISECONDS) }

		cancelled.set(true)

		answer.get(10, TimeUnit.SECONDS).exceptionOrNull().shouldBeInstanceOf<InterruptedIOException>()
	}

	test("a refusal a server may have sent keeps the login from requests of that kind alone, for 15 minutes") {
		val time = TestTimeSource()
		val guard = ProxyLoginGuard(time)
		guard.admit(login, mayBeRelayed = true) shouldBe GRANTED

		warningsLoggedDuring { guard.doubted(login) }.shouldBeEmpty()

		guard.admit(login, mayBeRelayed = true) shouldBe DOUBTFUL
		guard.admit(login) shouldBe GRANTED
		guard.undecided(login)
		time += 15.minutes - 1.seconds
		guard.admit(login, mayBeRelayed = true) shouldBe DOUBTFUL
		time += 1.seconds
		guard.admit(login, mayBeRelayed = true) shouldBe GRANTED
	}

	test("a doubtful login is tried by one request at a time, although the proxy took it a moment ago") {
		val guard = ProxyLoginGuard(TestTimeSource(), patience = 1.hours)
		guard.admit(login)
		guard.accepted(login)
		guard.admit(login, mayBeRelayed = true)
		guard.doubted(login)

		guard.admit(login) shouldBe GRANTED
		val second = askElsewhere(guard)
		shouldBeWaiting(second)
		askElsewhere(guard, mayBeRelayed = true).get(10, TimeUnit.SECONDS) shouldBe DOUBTFUL

		guard.accepted(login)

		second.get(10, TimeUnit.SECONDS) shouldBe GRANTED
		askElsewhere(guard, mayBeRelayed = true).get(10, TimeUnit.SECONDS) shouldBe GRANTED
	}

	test("a request let through may go on sending the login until another's outcome withholds it, and never waits") {
		val guard = ProxyLoginGuard(TestTimeSource())
		guard.admit(login)
		guard.stillAdmits(login) shouldBe GRANTED

		guard.doubted(login)
		guard.stillAdmits(login) shouldBe GRANTED
		guard.stillAdmits(login, mayBeRelayed = true) shouldBe DOUBTFUL

		guard.admit(login)
		guard.refused(login)
		guard.stillAdmits(login) shouldBe PAUSED
		guard.stillAdmits(login, mayBeRelayed = true) shouldBe PAUSED
	}

	test("a doubtful login the proxy then refuses is paused for every request") {
		val guard = ProxyLoginGuard(TestTimeSource())
		guard.admit(login, mayBeRelayed = true)
		guard.doubted(login)
		guard.admit(login)

		warningsLoggedDuring { guard.refused(login) }.size shouldBe 1

		guard.admit(login) shouldBe PAUSED
		guard.admit(login, mayBeRelayed = true) shouldBe PAUSED
	}
})
