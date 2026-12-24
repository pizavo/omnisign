package cz.pizavo.omnisign.data.service

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [Pkcs11ListingLimit] returns what the listing of a token returns or throws, and gives up on one that
 * takes longer than its limit with the error that the token does not answer. A listing given up is cancelled, as is one
 * whose caller is cancelled, so that one waiting for its turn ends; one that cannot be cancelled, as a call into a
 * PKCS#11 library cannot, runs on to its end, during which the token is not asked again, and a failure it ends with is
 * logged, as nobody else learns of it. Time is virtual, and a listing that ignores its cancellation stands for a call
 * into a library.
 */
class Pkcs11ListingLimitTest : FunSpec({

	val card = TokenInfo(id = "pkcs11-CARD", name = "Card", type = TokenType.PKCS11, path = "/lib/opensc.so")
	val otherCard = card.copy(id = "pkcs11-OTHER", name = "Other card")
	val notAnswering = SigningError.tokenNotAnswering("Card")

	/** A limit of thirty seconds in the virtual time of this test scope, in which a listing may fail. */
	fun TestScope.limit(): Pkcs11ListingLimit {
		val background = backgroundScope.coroutineContext
		return Pkcs11ListingLimit(30.seconds, CoroutineScope(background + SupervisorJob(background.job)))
	}

	/** The warnings that [Pkcs11ListingLimit] logs while [action] runs. */
	suspend fun warningsOf(action: suspend () -> Unit): List<ILoggingEvent> {
		val logger = LoggerFactory.getLogger(Pkcs11ListingLimit::class.java.name) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			action()
		} finally {
			logger.detachAppender(appender)
		}
		return appender.list.filter { it.level == Level.WARN }
	}

	test("a listing may take thirty seconds by default") {
		Pkcs11ListingLimit.DEFAULT_TIMEOUT shouldBe 30.seconds
	}

	test("what a listing returns within the limit is returned, be it certificates or an error, with nothing logged") {
		runTest {
			val limit = limit()
			val refused = SigningError.unlockTokenFailed("CKR_DEVICE_ERROR")

			warningsOf {
				limit.run(card) { delay(29.seconds); "listed".right() }.shouldBeRight() shouldBe "listed"
				limit.run(card) { refused.left() }.shouldBeLeft() shouldBe refused
			}.shouldBeEmpty()
		}
	}

	test("what a listing throws within the limit is thrown on") {
		runTest {
			val limit = limit()

			shouldThrow<NoClassDefFoundError> {
				limit.run<Unit>(card) { throw NoClassDefFoundError("sun/security/pkcs11/P11KeyStore") }
			}.message shouldBe "sun/security/pkcs11/P11KeyStore"
		}
	}

	test("a listing that takes longer than the limit is given up, cancelled and logged") {
		runTest {
			val limit = limit()
			var cancelled = false

			val warnings = warningsOf {
				limit.run<Unit>(card) {
					try {
						awaitCancellation()
					} finally {
						cancelled = true
					}
				}.shouldBeLeft() shouldBe notAnswering
			}
			runCurrent()

			currentTime shouldBe 30_000
			cancelled shouldBe true
			warnings.single().formattedMessage shouldContain "token 'Card' took longer than 30s"
		}
	}

	test("a token is not asked again while a listing of it given up has not ended, and is asked once it has") {
		runTest {
			val limit = limit()
			val answer = CompletableDeferred<Unit>()
			limit.run(card) { withContext(NonCancellable) { answer.await().right() } }.shouldBeLeft()
			var asked = 0
			val listing: suspend () -> OperationResult<Unit> = { asked++; Unit.right() }

			limit.run(card, listing).shouldBeLeft() shouldBe notAnswering
			currentTime shouldBe 30_000
			asked shouldBe 0
			limit.run(otherCard, listing).shouldBeRight()

			answer.complete(Unit)
			runCurrent()
			limit.run(card, listing).shouldBeRight()
			asked shouldBe 2
		}
	}

	test("a listing whose caller is cancelled is cancelled with it, though the caller does not wait for it to end") {
		runTest {
			val limit = limit()
			val waiting = CompletableDeferred<Unit>()
			var loggedIn = false

			val search = launch(start = CoroutineStart.UNDISPATCHED) {
				limit.run(card) {
					waiting.await()
					loggedIn = true
					Unit.right()
				}
			}
			runCurrent()
			search.cancelAndJoin()
			waiting.complete(Unit)
			runCurrent()

			loggedIn shouldBe false
			currentTime shouldBe 0
		}
	}

	test("a failure of a listing that was given up is logged, and an end without one is not") {
		runTest {
			val limit = limit()

			val warnings = warningsOf {
				limit.run<Unit>(card) {
					withContext(NonCancellable) { delay(1.minutes) }
					throw IllegalStateException("CKR_DEVICE_REMOVED")
				}.shouldBeLeft()
				limit.run<Unit>(otherCard) { withContext(NonCancellable) { delay(1.minutes) }.right() }.shouldBeLeft()
				delay(2.minutes)
			}

			warnings.mapNotNull { it.throwableProxy?.message } shouldBe listOf("CKR_DEVICE_REMOVED")
			warnings.map { it.formattedMessage }.count { "after it was given up" in it } shouldBe 1
		}
	}

	test("the searches of different tokens do not share one limit") {
		runTest {
			val limit = limit()

			val slow = async { limit.run(card) { delay(20.seconds); 1.right() } }
			delay(15.seconds)
			val later = async { limit.run(otherCard) { delay(20.seconds); 2.right() } }

			slow.await().shouldBeRight() shouldBe 1
			later.await().shouldBeRight() shouldBe 2
		}
	}
})
