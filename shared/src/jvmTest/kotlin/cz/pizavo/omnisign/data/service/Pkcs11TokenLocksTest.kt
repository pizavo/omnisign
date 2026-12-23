package cz.pizavo.omnisign.data.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin

/**
 * Verifies that [Pkcs11TokenLocks] lets one caller at a time use a token and none wait for another token's, that a
 * lock given back twice is not taken from whoever holds it by then, that an action gives the lock back however it
 * ends, and that a caller cancelled while it waits holds nothing.
 *
 * A caller that has to wait is started undispatched, so it has reached the lock once the test goes on.
 */
class Pkcs11TokenLocksTest : FunSpec({

	timeout = 60_000

	/** Take the lock of [tokenId] in [locks], in the test's thread until that has to wait. */
	fun CoroutineScope.taking(locks: Pkcs11TokenLocks, tokenId: String): Deferred<Pkcs11TokenLocks.Lease> =
		async(start = CoroutineStart.UNDISPATCHED) { locks.acquire(tokenId) }

	test("a token's lock is held by one caller at a time, and the next one gets it once it is given back") {
		val locks = Pkcs11TokenLocks()
		val first = locks.acquire("a")
		val second = taking(locks, "a")

		second.isCompleted shouldBe false
		first.release()

		second.await().release()
		taking(locks, "a").isCompleted shouldBe true
	}

	test("a token's lock does not keep another token waiting") {
		val locks = Pkcs11TokenLocks()
		locks.acquire("a")

		taking(locks, "b").isCompleted shouldBe true
	}

	test("a lock given back twice is not taken from the caller that holds it by then") {
		val locks = Pkcs11TokenLocks()
		val first = locks.acquire("a")
		first.release()
		locks.acquire("a")

		first.release()

		val third = taking(locks, "a")
		val waits = !third.isCompleted
		third.cancelAndJoin()
		waits shouldBe true
	}

	test("a caller cancelled while it waits holds nothing, and the lock goes to the next") {
		val locks = Pkcs11TokenLocks()
		val first = locks.acquire("a")
		val cancelled = taking(locks, "a")
		val next = taking(locks, "a")

		cancelled.cancelAndJoin()
		val nextWaits = !next.isCompleted
		first.release()

		next.await().release()
		nextWaits shouldBe true
		taking(locks, "a").isCompleted shouldBe true
	}

	test("an action runs with the lock held and returns its result") {
		val locks = Pkcs11TokenLocks()

		val othersWait = locks.withLock("a") {
			val other = taking(locks, "a")
			(!other.isCompleted).also { other.cancelAndJoin() }
		}

		othersWait shouldBe true
		taking(locks, "a").isCompleted shouldBe true
	}

	listOf(IllegalStateException("CKR_DEVICE_ERROR"), NoClassDefFoundError("jdk/net/Sockets")).forEach { failure ->
		test("an action that ends with ${failure::class.simpleName} gives the lock back") {
			val locks = Pkcs11TokenLocks()

			shouldThrow<Throwable> { locks.withLock("a") { throw failure } }.message shouldBe failure.message

			taking(locks, "a").isCompleted shouldBe true
		}
	}

	test("an action cancelled while it runs gives the lock back") {
		val locks = Pkcs11TokenLocks()
		val running = CompletableDeferred<Unit>()
		val action = async {
			locks.withLock("a") {
				running.complete(Unit)
				CompletableDeferred<Unit>().await()
			}
		}
		running.await()

		action.cancelAndJoin()

		taking(locks, "a").isCompleted shouldBe true
	}
})
