package cz.pizavo.omnisign.data.service

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.service.TokenListingAccess.NoPin
import cz.pizavo.omnisign.data.service.TokenListingAccess.StoredPin
import cz.pizavo.omnisign.data.service.TokenListingAccess.TypedPin
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [TokenListingLimit] returns what the listing of a token returns or throws, and gives up on one that
 * takes longer than its limit with the error that the token does not answer. A store of the system, in which the user
 * may have to answer a window, has longer and an error of its own.
 *
 * One listing of a token runs at a time: a search that finds one under way waits for it to end, for what is left of its
 * time, does not take its answer over, and shares a new one only with searches that list the token in the same way. A
 * listing that nobody waits for any more is cancelled, so that one waiting for its turn ends; one that cannot be, as a
 * call into a PKCS#11 library cannot, is given up when its time is over all the same. The token is not asked again
 * before such a listing has ended, and a failure it ends with is logged, as nobody else learns of it.
 *
 * Time is virtual, and a listing that ignores its cancellation stands for a call into a library. It ends after a day in
 * any case, so that a listing without a limit fails its test rather than never ending it. One test uses real threads,
 * which it blocks for ten seconds at most.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TokenListingLimitTest : FunSpec({

	timeout = 30_000

	val card = TokenInfo("pkcs11-CARD", "Card", TokenType.PKCS11, path = "/lib/opensc.so", pkcs11SlotId = 1L)
	val otherCard = card.copy(id = "pkcs11-OTHER", name = "Other card")
	val store = TokenInfo(id = "store", name = "Store", type = TokenType.WINDOWS_MY, requiresPin = false)
	val storedPin = StoredPin("1234".sensitive())
	val notAnswering = SigningError.tokenNotAnswering("Card")

	/**
	 * A limit with its default times, in the virtual time of this test scope. Its listings, which may fail, run on
	 * [dispatcher].
	 */
	fun <T> TestScope.limit(
		dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
		timer: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
	): TokenListingLimit<T> {
		val background = backgroundScope.coroutineContext
		return TokenListingLimit(
			scope = CoroutineScope(background + SupervisorJob(background.job) + dispatcher),
			timer = timer,
		)
	}

	/** Wait for [answer] or for a day, whichever comes first, ignoring a cancellation as a call into a library does. */
	suspend fun hangUntil(answer: CompletableDeferred<Unit>) {
		withContext(NonCancellable) { withTimeoutOrNull(1.days) { answer.await() } }
	}

	/** The warnings that [TokenListingLimit] logs while [action] runs. */
	suspend fun warningsOf(action: suspend () -> Unit): List<ILoggingEvent> {
		val logger = LoggerFactory.getLogger(TokenListingLimit::class.java.name) as Logger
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

	listOf(TokenType.WINDOWS_MY, TokenType.MACOS_KEYCHAIN).forEach { type ->
		test("a listing of the store $type may take five minutes, and is then given up with an error that fits it") {
			runTest {
				val limit = limit<String>()
				val keyStore = store.copy(type = type)

				limit.run(keyStore, NoPin) { delay(299.seconds); "listed".right() }.shouldBeRight() shouldBe "listed"
				repeat(2) {
					limit.run(keyStore, NoPin) { hangUntil(CompletableDeferred()); "too late".right() }
						.shouldBeLeft() shouldBe SigningError.storeNotAnswering("Store")
				}

				currentTime shouldBe 599_000
			}
		}
	}

	test("what a listing returns within the limit is returned, be it certificates or an error, with nothing logged") {
		runTest {
			val limit = limit<String>()
			val refused = SigningError.unlockTokenFailed("CKR_DEVICE_ERROR")

			warningsOf {
				limit.run(card, storedPin) { delay(29.seconds); "listed".right() }.shouldBeRight() shouldBe "listed"
				limit.run(card, storedPin) { refused.left() }.shouldBeLeft() shouldBe refused
				delay(1.minutes)
			}.shouldBeEmpty()
		}
	}

	test("nothing of a listing that has ended is kept until its time is over, as it holds a PIN") {
		runTest {
			val listings = SupervisorJob(backgroundScope.coroutineContext.job)
			val dispatcher = StandardTestDispatcher(testScheduler)
			val limit = TokenListingLimit<Unit>(scope = CoroutineScope(listings + dispatcher), timer = dispatcher)

			limit.run(card, storedPin) { listings.children.count() shouldBe 2; Unit.right() }.shouldBeRight()
			runCurrent()

			listings.children.count() shouldBe 0
			currentTime shouldBe 0
		}
	}

	test("what a listing throws within the limit is thrown on") {
		runTest {
			val limit = limit<Unit>()

			shouldThrow<NoClassDefFoundError> {
				limit.run(card, storedPin) { throw NoClassDefFoundError("sun/security/pkcs11/P11KeyStore") }
			}.message shouldBe "sun/security/pkcs11/P11KeyStore"
		}
	}

	test("a listing that takes longer than the limit is given up, cancelled and logged") {
		runTest {
			val limit = limit<Unit>()
			var cancelled = false

			val warnings = warningsOf {
				limit.run(card, storedPin) {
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
			warnings.single().formattedMessage shouldContain "of 'Card' took longer than 30s"
		}
	}

	test("a token is not asked again while a listing of it given up has not ended, and is asked once it has") {
		runTest {
			val limit = limit<Unit>()
			val answer = CompletableDeferred<Unit>()
			limit.run(card, storedPin) { hangUntil(answer).right() }.shouldBeLeft()
			var asked = 0
			val listing: suspend () -> OperationResult<Unit> = { asked++; Unit.right() }

			listOf(storedPin, NoPin).forEach { access ->
				limit.run(card, access, listing).shouldBeLeft() shouldBe notAnswering
			}
			currentTime shouldBe 30_000
			asked shouldBe 0
			limit.run(otherCard, storedPin, listing).shouldBeRight()

			answer.complete(Unit)
			runCurrent()
			limit.run(card, storedPin, listing).shouldBeRight()
			asked shouldBe 2
		}
	}

	test("searches cancelled one after the other leave one listing of a store that hangs, which is given up in time") {
		runTest {
			val limit = limit<Unit>()
			var listings = 0
			val listing: suspend () -> OperationResult<Unit> = { listings++; hangUntil(CompletableDeferred()).right() }

			repeat(4) {
				val search = launch { limit.run(store, NoPin, listing) }
				delay(1.minutes)
				search.cancelAndJoin()
			}
			repeat(2) {
				limit.run(store, NoPin, listing).shouldBeLeft() shouldBe SigningError.storeNotAnswering("Store")
				currentTime shouldBe 5.minutes.inWholeMilliseconds
			}

			listings shouldBe 1
		}
	}

	test("a listing is given up when its time is over though no search waits for it any more") {
		runTest {
			val limit = limit<Unit>()

			val search = launch { limit.run(store, NoPin) { hangUntil(CompletableDeferred()).right() } }
			delay(1.minutes)
			search.cancelAndJoin()
			delay(4.minutes)

			limit.run(store, NoPin) { Unit.right() }.shouldBeLeft() shouldBe SigningError.storeNotAnswering("Store")
			currentTime shouldBe 5.minutes.inWholeMilliseconds
		}
	}

	test("searches that find a listing under way wait for its end, and share a new one rather than take its answer") {
		runTest {
			val limit = limit<Int>()
			var listings = 0
			var atOnce = 0
			val listing: suspend () -> OperationResult<Int> = {
				val number = ++listings
				atOnce++ shouldBe 0
				delay(20.seconds)
				atOnce--
				number.right()
			}

			val first = async { limit.run(card, storedPin, listing) }
			delay(5.seconds)
			val later = List(3) { async { limit.run(card, storedPin, listing) } }

			first.await().shouldBeRight() shouldBe 1
			currentTime shouldBe 20_000
			later.awaitAll().map { it.shouldBeRight() } shouldBe listOf(2, 2, 2)
			currentTime shouldBe 40_000
		}
	}

	mapOf(
		"another stored PIN" to (card to StoredPin("0000".sensitive())),
		"the same PIN, but typed," to (card to TypedPin("1234".sensitive())),
		"no PIN" to (card to NoPin),
		"the same PIN in another slot" to (card.copy(pkcs11SlotId = 2L) to storedPin),
	).forEach { (kind, other) ->
		test("a listing with $kind is never answered by one with a stored PIN, but waits for it") {
			runTest {
				val limit = limit<String>()

				val first = async { limit.run(card, storedPin) { delay(10.seconds); "first".right() } }
				delay(1.seconds)
				val same = async { limit.run(card, storedPin) { delay(10.seconds); "same".right() } }
				val different = async {
					limit.run(other.first, other.second) { delay(10.seconds); "different".right() }
				}

				listOf(first, same, different).awaitAll().map { it.shouldBeRight() } shouldBe
					listOf("first", "same", "different")
				currentTime shouldBe 30_000
			}
		}
	}

	test("a listing that begins while the one before it is being forgotten is not forgotten with it") {
		runTest {
			val queue = StandardTestDispatcher(testScheduler)
			var whenTimerIsCalled: (() -> Unit)? = null
			val limit = limit<Int>(
				timer = object : CoroutineDispatcher() {
					override fun dispatch(context: CoroutineContext, block: Runnable) {
						queue.dispatch(context, block)
						val action = whenTimerIsCalled
						whenTimerIsCalled = null
						action?.invoke()
					}
				},
			)
			var listings = 0
			val listing: suspend () -> OperationResult<Int> = {
				val number = ++listings
				delay(10.seconds)
				number.right()
			}

			val first = async { limit.run(card, storedPin, listing) }
			runCurrent()
			var second: Deferred<OperationResult<Int>>? = null
			whenTimerIsCalled = {
				second = async(start = CoroutineStart.UNDISPATCHED) { limit.run(card, storedPin, listing) }
			}
			first.await().shouldBeRight() shouldBe 1
			runCurrent()
			listings shouldBe 2

			val third = async { limit.run(card, storedPin, listing) }
			runCurrent()
			listings shouldBe 2
			second.shouldNotBeNull().await().shouldBeRight() shouldBe 2
			third.await().shouldBeRight() shouldBe 3
			currentTime shouldBe 30_000
		}
	}

	test("a listing whose only search is cancelled is cancelled with it, which does not wait for it to end") {
		runTest {
			val limit = limit<Unit>()
			val waiting = CompletableDeferred<Unit>()
			var loggedIn = false

			val search = launch {
				limit.run(card, storedPin) {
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

	listOf(1, 2).forEach { cancelled ->
		val outcome = if (cancelled == 1) "goes on for the other one when one" else "is cancelled when each"

		test("a listing that two searches share $outcome of them is cancelled") {
			runTest {
				val limit = limit<Unit>()
				var ended = false

				launch { limit.run(card, storedPin) { delay(1.seconds).right() } }
				runCurrent()
				val searches = List(2) {
					async { limit.run(card, storedPin) { delay(10.seconds); ended = true; Unit.right() } }
				}
				delay(2.seconds)
				searches.take(cancelled).forEach { it.cancelAndJoin() }
				delay(1.minutes)

				ended shouldBe (cancelled == 1)
				searches.drop(cancelled).forEach { it.await().shouldBeRight() }
			}
		}
	}

	test("a search does not join a listing whose own search was cancelled by then, but waits for it to end") {
		runTest {
			val limit = limit<String>(UnconfinedTestDispatcher(testScheduler))
			lateinit var cancelled: Job

			launch { limit.run(card, storedPin) { delay(10.seconds); "first".right() } }
			runCurrent()
			cancelled = launch {
				limit.run(card, storedPin) {
					cancelled.cancel()
					withContext(NonCancellable) { delay(5.seconds) }
					"cancelled".right()
				}
			}
			val later = async { limit.run(card, storedPin) { "later".right() } }

			later.await().shouldBeRight() shouldBe "later"
			currentTime shouldBe 15_000
		}
	}

	listOf("before its listing begins" to true, "while its listing runs" to false).forEach { (moment, before) ->
		test("a search cancelled $moment ends cancelled${if (before) ", and begins none" else ""}") {
			runTest {
				val limit = limit<String>(UnconfinedTestDispatcher(testScheduler))
				lateinit var search: Job
				var listings = 0
				var outcome: OperationResult<String>? = null

				search = launch {
					if (before) search.cancel()
					outcome = limit.run(card, storedPin) {
						listings++
						search.cancel()
						"listed".right()
					}
				}
				search.join()

				outcome.shouldBeNull()
				listings shouldBe if (before) 0 else 1
			}
		}
	}

	test("whoever is about to ask for a PIN waits for the listing under way, and learns whether the token answers") {
		runTest {
			val limit = limit<Unit>()
			val answer = CompletableDeferred<Unit>()
			limit.awaitEarlier(card).shouldBeNull()

			launch { limit.run(card, storedPin) { delay(10.seconds).right() } }
			runCurrent()
			limit.awaitEarlier(card).shouldBeNull()
			currentTime shouldBe 10_000

			launch { limit.run(card, storedPin) { hangUntil(answer).right() } }
			runCurrent()
			repeat(2) {
				limit.awaitEarlier(card) shouldBe notAnswering
				currentTime shouldBe 40_000
			}

			answer.complete(Unit)
			runCurrent()
			limit.awaitEarlier(card).shouldBeNull()
		}
	}

	test("a failure of a listing that was given up is logged, and an end without one is not") {
		runTest {
			val limit = limit<Unit>()

			val warnings = warningsOf {
				limit.run(card, storedPin) {
					withContext(NonCancellable) { delay(1.minutes) }
					throw IllegalStateException("CKR_DEVICE_REMOVED")
				}.shouldBeLeft()
				limit.run(otherCard, storedPin) { withContext(NonCancellable) { delay(1.minutes) }.right() }
					.shouldBeLeft()
				delay(2.minutes)
			}

			warnings.mapNotNull { it.throwableProxy?.message } shouldBe listOf("CKR_DEVICE_REMOVED")
			warnings.map { it.formattedMessage }.count { "after it was given up" in it } shouldBe 1
		}
	}

	test("the searches of different tokens do not share one limit") {
		runTest {
			val limit = limit<Int>()

			val slow = async { limit.run(card, storedPin) { delay(20.seconds); 1.right() } }
			delay(15.seconds)
			val later = async { limit.run(otherCard, storedPin) { delay(20.seconds); 2.right() } }

			slow.await().shouldBeRight() shouldBe 1
			later.await().shouldBeRight() shouldBe 2
			currentTime shouldBe 35_000
		}
	}

	test("listings that block more threads than the IO dispatcher has are given up in time, also for searches on it") {
		val answer = CountDownLatch(1)
		val limit = TokenListingLimit<Unit>(timeout = 200.milliseconds)

		try {
			val searches = List(80) { index ->
				CoroutineScope(Dispatchers.IO).async {
					limit.run(card.copy(id = "pkcs11-$index"), storedPin) {
						answer.await(10, TimeUnit.SECONDS)
						Unit.right()
					}
				}
			}

			withTimeout(5.seconds) { searches.awaitAll() }.forEach { it.shouldBeLeft() shouldBe notAnswering }
		} finally {
			answer.countDown()
		}
	}
})
