package cz.pizavo.omnisign.api

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Verifies that [DocumentOperationLimiter] runs operations off the caller's thread, never more of
 * them at once than it allows, and frees an operation's turn whether the operation returns, fails or
 * is cancelled, and that a free turn goes to the waiting client with the fewest operations running,
 * among equals to the one that has waited longest.
 *
 * The tests of who gets the next turn drive [SimulatedClients] in virtual time, which checks the
 * limiter after every event; the others run on real threads.
 */
class DocumentOperationLimiterTest : FunSpec({

	val alice = addressKeyOf("192.0.2.1")
	val bob = addressKeyOf("192.0.2.2")
	val carol = addressKeyOf("192.0.2.3")

	test("an operation runs off the thread of the call that started it") {
		val limiter = DocumentOperationLimiter(maxConcurrent = 1)
		Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { callThread ->
			withContext(callThread) {
				val caller = Thread.currentThread()
				limiter.execute(alice) { Thread.currentThread() } shouldNotBe caller
			}
		}
	}

	test("no more operations of one client run at once than the limit, and the rest wait for a turn") {
		val limiter = DocumentOperationLimiter(maxConcurrent = LIMIT)
		val running = AtomicInteger()
		val mostRunning = AtomicInteger()
		val firstOnesStarted = CountDownLatch(LIMIT)
		val release = CountDownLatch(1)
		val finished = AtomicInteger()

		withTimeout(TIMEOUT_MILLIS) {
			coroutineScope {
				val operations = List(OPERATIONS) {
					async(Dispatchers.Default) {
						limiter.execute(alice) {
							mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
							firstOnesStarted.countDown()
							release.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
							running.decrementAndGet()
							finished.incrementAndGet()
						}
					}
				}
				firstOnesStarted.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) shouldBe true
				Thread.sleep(SETTLE_MILLIS)
				running.get() shouldBe LIMIT
				release.countDown()
				operations.awaitAll()
			}
		}

		mostRunning.get() shouldBe LIMIT
		finished.get() shouldBe OPERATIONS
	}

	test("operations that come, end and are cancelled on many threads at once leave no turn taken") {
		val limiter = DocumentOperationLimiter(maxConcurrent = LIMIT)
		val running = AtomicInteger()
		val mostRunning = AtomicInteger()

		withTimeout(TIMEOUT_MILLIS) {
			coroutineScope {
				repeat(MANY_OPERATIONS) { number ->
					val call = launch(Dispatchers.Default) {
						limiter.execute(addressKeyOf("192.0.2.${number % 5}")) {
							mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
							Thread.yield()
							running.decrementAndGet()
						}
					}
					if (number % 3 == 0) launch(Dispatchers.Default) { call.cancel() }
				}
			}
		}

		mostRunning.get() shouldBeLessThanOrEqual LIMIT
		limiter.operationsByClient().shouldBeEmpty()
	}

	test("an operation that fails passes its exception on and frees its turn") {
		val limiter = DocumentOperationLimiter(maxConcurrent = 1)

		shouldThrow<IllegalStateException> {
			limiter.execute<Unit>(alice) { error("DSS failed") }
		}.message shouldBe "DSS failed"

		withTimeout(TIMEOUT_MILLIS) {
			limiter.execute(alice) { "next" } shouldBe "next"
		}
	}

	test("a limit that would let nothing run is refused") {
		shouldThrow<IllegalArgumentException> { DocumentOperationLimiter(maxConcurrent = 0) }
	}

	test("while nobody else waits, one client takes every turn, and its requests go in the order they came") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 3)
			val requests = List(5) { clients.send(alice) }
			clients.running shouldBe requests.take(3)

			clients.end(requests[1])
			clients.running shouldBe listOf(requests[0], requests[2], requests[3])
		}
	}

	test("with one turn in all, a later client comes next, before the queue of the client that had it") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 1)
			val queue = List(3) { clients.send(alice) }
			val later = clients.send(bob)

			clients.end(queue[0])
			clients.running shouldBe listOf(later)
			clients.end(later)
			clients.running shouldBe listOf(queue[1])
		}
	}

	test("a free turn goes to the waiting client with the fewest operations running") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 3)
			val ofAlice = List(4) { clients.send(alice) }
			val ofBob = List(2) { clients.send(bob) }
			val ofCarol = clients.send(carol)

			clients.end(ofAlice[0])
			clients.running shouldBe listOf(ofAlice[1], ofAlice[2], ofBob[0])
			clients.end(ofAlice[1])
			clients.running shouldBe listOf(ofAlice[2], ofBob[0], ofCarol)
			clients.end(ofAlice[2])
			clients.running shouldBe listOf(ofBob[0], ofCarol, ofAlice[3])
		}
	}

	test("among clients with equally many operations running, one that has just had a turn stands behind the others") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 3)
			val ofAlice = List(2) { clients.send(alice) }
			val ofCarol = mutableListOf(clients.send(carol))
			val ofBob = List(2) { clients.send(bob) }
			ofCarol += clients.send(carol)

			clients.end(ofAlice[0])
			clients.running shouldBe listOf(ofAlice[1], ofCarol[0], ofBob[0])
			clients.end(ofAlice[1])
			clients.running shouldBe listOf(ofCarol[0], ofBob[0], ofCarol[1])
		}
	}

	test("among clients with equally many operations running, one that begins to wait later stands behind the others") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 3)
			val running = listOf(alice, bob, carol).map { clients.send(it) }
			val ofBob = clients.send(bob)
			clients.send(alice)

			clients.end(running[2])
			clients.running shouldBe listOf(running[0], running[1], ofBob)
		}
	}

	test("a call that is cancelled while it waits gives up its place, and its operation never runs") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 1)
			val first = clients.send(alice)
			val cancelled = clients.send(bob)
			val last = clients.send(carol)

			clients.cancel(cancelled)
			clients.end(first)
			clients.running shouldBe listOf(last)
		}
	}

	test("a call that is cancelled just as it gets its turn passes the turn on") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 1)
			val first = clients.send(alice)
			clients.send(bob)
			val last = clients.send(carol)

			clients.endAndCancelNext(first)
			clients.running shouldBe listOf(last)
		}
	}

	test("an operation whose call is cancelled keeps its turn until its blocking work has ended") {
		runTest {
			val clients = SimulatedClients(this, maxConcurrent = 1)
			val cancelled = clients.send(alice, blocking = true)
			val next = clients.send(bob)

			clients.cancel(cancelled)
			clients.running shouldBe listOf(cancelled)
			clients.end(cancelled)
			clients.running shouldBe listOf(next)
		}
	}

	test("in any order of arrivals, ends, failures and cancellations, each turn goes to the client it is due to") {
		repeat(RANDOM_ORDERS) { seed ->
			withClue("seed $seed") {
				runTest {
					val random = Random(seed)
					val clients = SimulatedClients(this, maxConcurrent = random.nextInt(1, 5))
					val senders = List(random.nextInt(1, 6)) { addressKeyOf("192.0.2.$it") }
					repeat(EVENTS) {
						val ofRunning = clients.running.randomOrNull(random)
						val ofWaiting = clients.waiting.randomOrNull(random)
						when (random.nextInt(12)) {
							in 0..6 -> clients.send(senders.random(random), blocking = random.nextBoolean())
							7, 8 -> ofRunning?.let { clients.end(it, failing = random.nextBoolean()) }
							9 -> ofRunning?.let { clients.endAndCancelNext(it) }
							10 -> ofRunning?.let { clients.cancel(it) }
							else -> ofWaiting?.let { clients.cancel(it) }
						}
					}
					while (clients.running.isNotEmpty()) clients.end(clients.running.first())
					clients.waiting shouldBe emptyList()
				}
			}
		}
	}
}) {
	companion object {

		/** The limit of the limiters that the tests on real threads drive. */
		private const val LIMIT = 2

		/** How many operations the concurrency test starts at once, more than [LIMIT]. */
		private const val OPERATIONS = 5

		/** How many operations come, end and are cancelled at once on real threads. */
		private const val MANY_OPERATIONS = 2_000

		/** How many random orders of events the last test tries. */
		private const val RANDOM_ORDERS = 300

		/** How many events one random order has, before everything still running or waiting ends. */
		private const val EVENTS = 60

		/** How long a test waits for an operation before it fails. */
		private const val TIMEOUT_MILLIS = 10_000L

		/** How long the concurrency test gives a waiting operation to start, wrongly, before it checks. */
		private const val SETTLE_MILLIS = 200L
	}
}
