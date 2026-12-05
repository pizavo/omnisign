package cz.pizavo.omnisign.data.service

import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies [Pkcs11SessionCache] storage, close-on-eviction semantics and the closing of a session
 * that has gone unused: a session is closed once it has gone unused for the idle time, each use
 * counts it again from then, and a session a signature has borrowed is not closed before the
 * signature hands it back; no countdown runs on for a session the cache no longer holds, and
 * shutting down takes the sessions from their countdowns before closing them, so a countdown that
 * runs out meanwhile closes none again. The held tokens are relaxed MockK [AbstractSignatureTokenConnection]s so
 * `close()` can be verified without real PKCS#11 hardware, and the idle countdowns run in virtual
 * time.
 */
class Pkcs11SessionCacheTest : FunSpec({

	/** An unlocked session of [token] that holds no keys. */
	fun session(token: AbstractSignatureTokenConnection) =
		Pkcs11SessionCache.CachedSession(token, emptyList())

	/** A cache whose idle countdowns, of five minutes, run in the virtual time of this test scope. */
	fun TestScope.idleCache() = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)

	/** Let [duration] of virtual time pass, running everything that falls due by its end. */
	fun TestScope.pass(duration: Duration) {
		advanceTimeBy(duration)
		runCurrent()
	}

	/** How many idle countdowns still run in the background scope of this test. */
	fun TestScope.countdowns() = backgroundScope.coroutineContext.job.children.count { it.isActive }

	test("a session may go unused for five minutes by default") {
		Pkcs11SessionCache.DEFAULT_IDLE_TIMEOUT shouldBe 5.minutes
	}

	test("get returns null for a token that is not unlocked") {
		Pkcs11SessionCache().get("absent").shouldBeNull()
	}

	test("put then get returns the stored session") {
		val cache = Pkcs11SessionCache()
		val stored = session(mockk(relaxed = true))
		cache.put("t1", stored)
		cache.get("t1") shouldBe stored
	}

	test("put for an existing id closes the superseded token and keeps the new one") {
		val cache = Pkcs11SessionCache()
		val old = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val fresh = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		cache.put("t1", session(old))
		cache.put("t1", session(fresh))
		verify(exactly = 1) { old.close() }
		verify(exactly = 0) { fresh.close() }
		cache.get("t1") shouldBe session(fresh)
	}

	test("invalidate closes and drops the session for that id") {
		val cache = Pkcs11SessionCache()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		cache.put("t1", session(token))
		cache.invalidate("t1")
		verify(exactly = 1) { token.close() }
		cache.get("t1").shouldBeNull()
	}

	test("invalidateAll closes and drops every held session") {
		val cache = Pkcs11SessionCache()
		val a = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val b = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		cache.put("a", session(a))
		cache.put("b", session(b))
		cache.invalidateAll()
		verify { a.close() }
		verify { b.close() }
		cache.get("a").shouldBeNull()
		cache.get("b").shouldBeNull()
	}

	test("close closes every held session") {
		val cache = Pkcs11SessionCache()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		cache.put("t1", session(token))
		cache.close()
		verify { token.close() }
	}

	test("closes a session once it has gone unused for the idle time, and the token is no longer unlocked") {
		runTest {
			val cache = idleCache()
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))

			pass(5.minutes - 1.milliseconds)
			verify(exactly = 0) { token.close() }

			pass(1.milliseconds)
			verify(exactly = 1) { token.close() }
			cache.get("t1").shouldBeNull()
		}
	}

	test("counts the idle time again from each get") {
		runTest {
			val cache = idleCache()
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))

			pass(4.minutes)
			cache.get("t1") shouldBe session(token)
			pass(4.minutes)
			verify(exactly = 0) { token.close() }

			pass(1.minutes)
			verify(exactly = 1) { token.close() }
		}
	}

	test("does not close a borrowed session, even after a get, and counts the idle time from its release") {
		runTest {
			val cache = idleCache()
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))

			cache.borrow("t1") shouldBe session(token)
			cache.get("t1") shouldBe session(token)
			pass(1.hours)
			verify(exactly = 0) { token.close() }

			cache.release("t1", token)
			pass(5.minutes - 1.milliseconds)
			verify(exactly = 0) { token.close() }
			pass(1.milliseconds)
			verify(exactly = 1) { token.close() }
		}
	}

	test("keeps a session borrowed twice until both hand it back, and ignores a release nothing borrowed") {
		runTest {
			val cache = idleCache()
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))

			cache.release("t1", token)
			cache.borrow("t1")
			cache.borrow("t1")
			cache.release("t1", token)
			pass(1.hours)
			verify(exactly = 0) { token.close() }

			cache.release("t1", token)
			pass(5.minutes)
			verify(exactly = 1) { token.close() }
		}
	}

	test("does not take the release of a replaced session for one of the session replacing it") {
		runTest {
			val cache = idleCache()
			val old = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val fresh = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(old))
			cache.borrow("t1")
			cache.put("t1", session(fresh))
			cache.borrow("t1")

			cache.release("t1", old)
			pass(1.hours)

			verify(exactly = 1) { old.close() }
			verify(exactly = 0) { fresh.close() }
		}
	}

	test("closes a session put again, or after an invalidation, only once it has gone unused itself") {
		runTest {
			val cache = idleCache()
			val first = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val second = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val third = mockk<AbstractSignatureTokenConnection>(relaxed = true)

			cache.put("t1", session(first))
			pass(3.minutes)
			cache.put("t1", session(second))
			pass(3.minutes)
			verify(exactly = 0) { second.close() }
			cache.invalidate("t1")
			cache.put("t1", session(third))
			pass(4.minutes)
			verify(exactly = 0) { third.close() }

			pass(1.minutes)
			verify(exactly = 1) { third.close() }
		}
	}

	test("close takes the sessions from their countdowns first, so one running out meanwhile closes none again") {
		runTest {
			val cache = idleCache()
			val first = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val second = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			every { first.close() } answers { pass(5.minutes) }
			cache.put("t1", session(first))
			cache.put("t2", session(second))

			cache.close()

			verify(exactly = 1) { first.close() }
			verify(exactly = 1) { second.close() }
			cache.get("t2").shouldBeNull()
		}
	}

	test("leaves no countdown running for a session it no longer holds") {
		runTest {
			val cache = idleCache()

			cache.put("t1", session(mockk(relaxed = true)))
			cache.put("t1", session(mockk(relaxed = true)))
			countdowns() shouldBe 1

			cache.put("t2", session(mockk(relaxed = true)))
			cache.invalidate("t1")
			countdowns() shouldBe 1

			cache.put("t3", session(mockk(relaxed = true)))
			cache.invalidateAll()
			countdowns() shouldBe 0

			cache.put("t4", session(mockk(relaxed = true)))
			cache.close()
			countdowns() shouldBe 0
		}
	}
})
