package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [Pkcs11SessionCache] storage, close-on-eviction semantics and the closing of a session
 * that has gone unused: a session is closed once it has gone unused for the idle time, each use
 * counts it again from then, and a session a signature has borrowed is not closed before the
 * signature hands it back, nor any before whoever uses its token gives the token's lock back, which only closing the
 * cache does not wait for; dropping every session, as a rescan does, waits for no token and hands out none of the
 * sessions any more, which are closed after that, by the next login to their token at the latest, whose own session
 * stays; everything else that closes a session waits for a token that hangs no longer than the timeout, and the token
 * is not ready for a login before it has closed; no countdown runs on for a session the cache no longer holds, and
 * a session put while its caller is cancelled is stored all the same, as nothing else would close
 * its token; a session stored while the one before it closes is closed too, as that close logs it out, and an
 * invalidation counts the logout even when its caller is cancelled; an idle session that closes leaves the
 * sessions of other tokens alone; a session put once the cache is closed is closed too;
 * invalidating every session, or closing the cache, waits for a put that holds the lock; a session put with its token's
 * generation read before the token was logged out, by an invalidation of it or of every session, or by the closing
 * of an idle session, is closed rather than kept; a token whose close ends with a JVM error keeps no other from
 * being closed or counted as logged out; shutting down waits for the tokens to log out
 * no longer than its timeout, logging the ones it left, and takes the sessions from their countdowns before
 * closing them, so a countdown that runs out meanwhile closes none again; with a zero timeout it does not wait for
 * them at all; one that hangs leaves no other logged in, whatever drops them, and all share the one timeout; a
 * logout that has begun already, however its session was dropped, is waited for too, as a put waits for the
 * token of a session it replaces or does not keep, and so is one whose thread is only about to start; an
 * interrupt neither cuts such a wait short nor starts its timeout again; and a token for which no thread can be
 * started is logged out without one.
 * The held tokens are
 * relaxed MockK [AbstractSignatureTokenConnection]s so `close()` can be verified without real PKCS#11
 * hardware, and the idle countdowns run in virtual time.
 */
class Pkcs11SessionCacheTest : FunSpec({

	/** An unlocked session of [token] that holds no keys. */
	fun session(token: AbstractSignatureTokenConnection) =
		Pkcs11SessionCache.CachedSession(token, emptyList())

	/** A cache whose idle countdowns, of five minutes, run in the virtual time of this test scope. */
	fun TestScope.idleCache() = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)

	/** Fails to start a thread, as when the system allows the process no more of them. */
	val noThread: (() -> Unit) -> Thread = { throw OutOfMemoryError("unable to create native thread") }

	/** Let [duration] of virtual time pass, running everything that falls due by its end. */
	fun TestScope.pass(duration: Duration) {
		advanceTimeBy(duration)
		runCurrent()
	}

	/** How many idle countdowns still run in the background scope of this test. */
	fun TestScope.countdowns() = backgroundScope.coroutineContext.job.children.count { it.isActive }

	/** Run [action] and return the warnings the cache logged meanwhile. */
	fun warningsOf(action: () -> Unit): List<ILoggingEvent> {
		val logger = LoggerFactory.getLogger(Pkcs11SessionCache::class.java.name) as Logger
		val previousLevel = logger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		logger.level = Level.WARN
		logger.isAdditive = false
		try {
			action()
		} finally {
			logger.detachAppender(appender)
			logger.level = previousLevel
			logger.isAdditive = true
		}
		return appender.list.filter { it.level == Level.WARN }
	}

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

	mapOf<String, suspend Pkcs11SessionCache.(Pkcs11SessionCache.CachedSession) -> Unit>(
		"replaces" to { put("t1", it); put("t1", session(mockk(relaxed = true))) },
		"does not keep, as it was logged out" to { put("t1", it, generation = -1) },
	).forEach { (kind, store) ->
		test("put returns once the token of a session it $kind has logged out") {
			val loggedOut = AtomicBoolean()
			val slow = mockk<AbstractSignatureTokenConnection> {
				every { close() } answers {
					Thread.sleep(200)
					loggedOut.set(true)
				}
			}

			Pkcs11SessionCache().store(session(slow))

			loggedOut.get() shouldBe true
		}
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
		cache.invalidateAll().join()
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

	/**
	 * A scope for the countdowns of a cache whose first dispatch counts [holdingLock] down and then blocks until
	 * [releaseLock] is counted down. A put starts its session's countdown with the cache's lock held, so the cache's
	 * first put holds the lock until then. Nothing dispatched to the scope ever runs.
	 */
	fun blockingFirstDispatch(holdingLock: CountDownLatch, releaseLock: CountDownLatch): CoroutineScope {
		val firstDispatch = AtomicBoolean(true)
		return CoroutineScope(object : CoroutineDispatcher() {
			override fun dispatch(context: CoroutineContext, block: Runnable) {
				if (firstDispatch.compareAndSet(true, false)) {
					holdingLock.countDown()
					releaseLock.await()
				}
			}
		})
	}

	test("put stores a session even when its caller is cancelled while it waits for the lock") {
		val holdingLock = CountDownLatch(1)
		val releaseLock = CountDownLatch(1)
		val cache = Pkcs11SessionCache(scope = blockingFirstDispatch(holdingLock, releaseLock))
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val holder = thread { runBlocking { cache.put("t1", session(mockk(relaxed = true))) } }

		try {
			withContext(Dispatchers.IO) { holdingLock.await(5, TimeUnit.SECONDS) } shouldBe true
			val storing = launch(start = CoroutineStart.UNDISPATCHED) { cache.put("t2", session(token)) }
			storing.cancel()
			releaseLock.countDown()
			storing.join()

			cache.get("t2") shouldBe session(token)
			verify(exactly = 0) { token.close() }
		} finally {
			releaseLock.countDown()
			holder.join()
		}
	}

	test("invalidateAll drops the session of a put it has to wait for, even when its caller is cancelled meanwhile") {
		val holdingLock = CountDownLatch(1)
		val releaseLock = CountDownLatch(1)
		val cache = Pkcs11SessionCache(scope = blockingFirstDispatch(holdingLock, releaseLock))
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val holder = thread { runBlocking { cache.put("t1", session(token)) } }

		try {
			withContext(Dispatchers.IO) { holdingLock.await(5, TimeUnit.SECONDS) } shouldBe true
			val invalidating = launch(start = CoroutineStart.UNDISPATCHED) { cache.invalidateAll() }
			invalidating.cancel()
			releaseLock.countDown()
			invalidating.join()

			cache.get("t1").shouldBeNull()
			cache.readyForLogin("t1") shouldBe true
			verify(exactly = 1) { token.close() }
		} finally {
			releaseLock.countDown()
			holder.join()
		}
	}

	test("invalidateAll logs the other tokens out while one does not answer") {
		val answer = CountDownLatch(1)
		val hanging = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
		val others = List(2) { mockk<AbstractSignatureTokenConnection>(relaxed = true) }
		val cache = Pkcs11SessionCache()
		cache.put("hanging", session(hanging))
		others.forEachIndexed { index, token -> cache.put("other-$index", session(token)) }

		try {
			withTimeout(10.seconds) { cache.invalidateAll() }

			others.forEach { token -> verify(timeout = 5_000, exactly = 1) { token.close() } }
		} finally {
			answer.countDown()
		}
	}

	test("every token is logged out when no thread can be started for it, and a warning says why") {
		val tokens = List(2) { mockk<AbstractSignatureTokenConnection>(relaxed = true) }
		val cache = Pkcs11SessionCache(startThread = noThread)
		tokens.forEachIndexed { index, token -> cache.put("t$index", session(token)) }

		val warnings = warningsOf { runBlocking { cache.invalidateAll().join() } }

		tokens.forEach { token -> verify(exactly = 1) { token.close() } }
		warnings.map { it.throwableProxy.message } shouldBe List(2) { "unable to create native thread" }
	}

	test("the logout of an idle session is counted when no thread can be started for it, too") {
		runTest {
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope, startThread = noThread)
			val late = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val generation = cache.generation("t1")
			cache.put("t1", session(mockk(relaxed = true)))

			pass(5.minutes)
			cache.put("t1", session(late), generation)

			cache.get("t1").shouldBeNull()
			verify(exactly = 1) { late.close() }
		}
	}

	test("the threads that log tokens out do not keep the process alive") {
		val daemon = AtomicBoolean()
		val cache = Pkcs11SessionCache()
		cache.put("t1", session(mockk { every { close() } answers { daemon.set(Thread.currentThread().isDaemon) } }))

		cache.invalidate("t1")

		daemon.get() shouldBe true
	}

	mapOf<String, suspend Pkcs11SessionCache.() -> Unit>(
		"an invalidation" to { invalidate("t1") },
		"a put in the place of its session" to { put("t1", session(mockk(relaxed = true))) },
		"the closing of the cache" to { close() },
	).forEach { (cause, drop) ->
		test("$cause waits for the token to log out although its thread is interrupted, which it stays") {
			val begun = CountDownLatch(1)
			val loggedOut = AtomicBoolean()
			val slow = mockk<AbstractSignatureTokenConnection> {
				every { close() } answers {
					begun.countDown()
					Thread.sleep(300)
					loggedOut.set(true)
				}
			}
			val waited = AtomicBoolean()
			val stillInterrupted = AtomicBoolean()
			val cache = Pkcs11SessionCache()
			cache.put("t1", session(slow))

			val caller = thread {
				runBlocking { cache.drop() }
				waited.set(loggedOut.get())
				stillInterrupted.set(Thread.currentThread().isInterrupted)
			}
			withContext(Dispatchers.IO) { begun.await(5, TimeUnit.SECONDS) } shouldBe true
			caller.interrupt()
			caller.join()

			waited.get() shouldBe true
			stillInterrupted.get() shouldBe true
		}
	}

	test("a JVM error from one token's close keeps neither the other tokens open nor the logouts uncounted") {
		val cache = Pkcs11SessionCache()
		val failing = mockk<AbstractSignatureTokenConnection> {
			every { close() } throws NoClassDefFoundError("sun/security/pkcs11/SunPKCS11")
		}
		val other = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val late = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val generation = cache.generation("t1")
		cache.put("t1", session(failing))
		cache.put("t2", session(other))

		cache.invalidateAll().join()
		cache.put("t1", session(late), generation)

		verify(exactly = 1) { failing.close() }
		verify(exactly = 1) { other.close() }
		verify(exactly = 1) { late.close() }
		cache.get("t1").shouldBeNull()
	}

	listOf(
		"a JVM error" to NoClassDefFoundError("sun/security/pkcs11/SunPKCS11"),
		"an exception" to ProviderException("Token has been removed"),
	).forEach { (kind, failure) ->
		test("a session whose close ends with $kind is logged as a warning only when that is a JVM error") {
			val cache = Pkcs11SessionCache()
			cache.put("t1", session(mockk { every { close() } throws failure }))

			val warnings = warningsOf { runBlocking { cache.invalidate("t1") } }

			warnings.map { it.throwableProxy.className } shouldBe
				listOf(failure).filterIsInstance<Error>().map { it::class.java.name }
			warnings.forEach { it.formattedMessage shouldContain "its token may stay logged in" }
		}
	}

	test("a session put with its token's generation read before an invalidation is closed rather than kept") {
		val cache = Pkcs11SessionCache()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val generation = cache.generation("t1")

		cache.invalidate("t1")
		cache.put("t1", session(token), generation)

		cache.get("t1").shouldBeNull()
		verify(exactly = 1) { token.close() }
	}

	test("a session put with its token's generation read before every session was invalidated is not kept") {
		val cache = Pkcs11SessionCache()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val generation = cache.generation("t1")

		cache.invalidateAll()
		cache.put("t1", session(token), generation)

		cache.get("t1").shouldBeNull()
		verify(exactly = 1) { token.close() }
	}

	test("a session put with its token's generation read before an idle session of it closed is not kept") {
		runTest {
			val cache = idleCache()
			val idle = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(idle))
			val generation = cache.generation("t1")

			pass(5.minutes)
			cache.put("t1", session(token), generation)

			verify(exactly = 1) { idle.close() }
			cache.get("t1").shouldBeNull()
			verify(exactly = 1) { token.close() }
		}
	}

	test("a session put with its token's generation read after the token was logged out, or another one was, is kept") {
		val cache = Pkcs11SessionCache()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		cache.invalidate("t1")
		val generation = cache.generation("t1")

		cache.invalidate("t2")
		cache.put("t1", session(token), generation)

		cache.get("t1") shouldBe session(token)
		verify(exactly = 0) { token.close() }
	}

	listOf<Pair<String, suspend TestScope.(Pkcs11SessionCache) -> Unit>>(
		"its token is invalidated" to { it.invalidate("t1") },
		"every session is invalidated" to { it.invalidateAll().join() },
		"it has gone unused" to { pass(5.minutes) },
	).forEach { (cause, drop) ->
		test("a session an unlock stores while the kept one closes, because $cause, is closed rather than kept") {
			runTest {
				val cache = idleCache()
				val stored = mockk<AbstractSignatureTokenConnection>(relaxed = true)
				val kept = mockk<AbstractSignatureTokenConnection> {
					every { close() } answers {
						runBlocking { cache.put("t1", session(stored), cache.generation("t1")) }
					}
				}
				cache.put("t1", session(kept), cache.generation("t1"))

				drop(cache)

				cache.get("t1").shouldBeNull()
				verify(exactly = 1) { kept.close() }
				verify(exactly = 1) { stored.close() }
				countdowns() shouldBe 0
			}
		}
	}

	test("invalidate counts the logout even when its caller is cancelled while it waits for the lock") {
		val holdingLock = CountDownLatch(1)
		val releaseLock = CountDownLatch(1)
		val cache = Pkcs11SessionCache(scope = blockingFirstDispatch(holdingLock, releaseLock))
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val generation = cache.generation("t1")
		val holder = thread { runBlocking { cache.put("t2", session(mockk(relaxed = true))) } }

		try {
			withContext(Dispatchers.IO) { holdingLock.await(5, TimeUnit.SECONDS) } shouldBe true
			val invalidating = launch(start = CoroutineStart.UNDISPATCHED) { cache.invalidate("t1") }
			invalidating.cancel()
			releaseLock.countDown()
			invalidating.join()

			cache.put("t1", session(token), generation)

			cache.get("t1").shouldBeNull()
			verify(exactly = 1) { token.close() }
		} finally {
			releaseLock.countDown()
			holder.join()
		}
	}

	test("an idle session that closes leaves another token's session and generation as they were") {
		runTest {
			val cache = idleCache()
			val idle = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val used = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(idle))
			pass(3.minutes)
			cache.put("t2", session(used))
			val generation = cache.generation("t2")

			pass(2.minutes)

			verify(exactly = 1) { idle.close() }
			verify(exactly = 0) { used.close() }
			cache.get("t2") shouldBe session(used)
			cache.generation("t2") shouldBe generation
		}
	}

	test("a session put once the cache is closed is closed rather than kept") {
		val cache = Pkcs11SessionCache()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val generation = cache.generation("t1")

		cache.close()
		cache.put("t1", session(token), generation)

		cache.get("t1").shouldBeNull()
		verify(exactly = 1) { token.close() }
	}

	test("close waits for a put that holds the lock, and closes the session it stores") {
		val holdingLock = CountDownLatch(1)
		val releaseLock = CountDownLatch(1)
		val cache = Pkcs11SessionCache(scope = blockingFirstDispatch(holdingLock, releaseLock))
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val holder = thread { runBlocking { cache.put("t1", session(token)) } }

		try {
			withContext(Dispatchers.IO) { holdingLock.await(5, TimeUnit.SECONDS) } shouldBe true
			val closer = thread { cache.close() }
			closer.join(300)
			closer.isAlive shouldBe true
			releaseLock.countDown()
			closer.join()

			verify(exactly = 1) { token.close() }
			cache.get("t1").shouldBeNull()
		} finally {
			releaseLock.countDown()
			holder.join()
		}
	}

	test("a token may take five seconds, by default, to log out as the cache closes") {
		Pkcs11SessionCache.DEFAULT_CLOSE_TIMEOUT shouldBe 5.seconds
	}

	test("close waits for the tokens to log out, and logs nothing when they do in time") {
		val loggedOut = AtomicBoolean()
		val token = mockk<AbstractSignatureTokenConnection> {
			every { close() } answers {
				Thread.sleep(300)
				loggedOut.set(true)
			}
		}
		val cache = Pkcs11SessionCache()
		cache.put("t1", session(token))

		val warnings = warningsOf { cache.close() }

		loggedOut.get() shouldBe true
		warnings.shouldBeEmpty()
	}

	/**
	 * Close this cache while [drop] drops the session it is handed, whose token takes 300 ms to log out, and check
	 * that the cache waits for that token and logs nothing.
	 */
	suspend fun Pkcs11SessionCache.shouldWaitForSessionDroppedBy(
		drop: suspend Pkcs11SessionCache.(Pkcs11SessionCache.CachedSession) -> Unit,
	) {
		val begun = CountDownLatch(1)
		val loggedOut = AtomicBoolean()
		val slow = mockk<AbstractSignatureTokenConnection> {
			every { close() } answers {
				begun.countDown()
				Thread.sleep(300)
				loggedOut.set(true)
			}
		}
		val dropping = thread { runBlocking { drop(session(slow)) } }

		withContext(Dispatchers.IO) { begun.await(5, TimeUnit.SECONDS) } shouldBe true
		val warnings = warningsOf { close() }

		loggedOut.get() shouldBe true
		warnings.shouldBeEmpty()
		dropping.join()
	}

	mapOf<String, suspend Pkcs11SessionCache.(Pkcs11SessionCache.CachedSession) -> Unit>(
		"an invalidation" to { put("t1", it); invalidate("t1") },
		"an invalidation of every session" to { put("t1", it); invalidateAll() },
		"a session put in the place of its own" to { put("t1", it); put("t1", session(mockk(relaxed = true))) },
		"a put that came after its logout" to { put("t1", it, generation = -1) },
	).forEach { (cause, drop) ->
		test("close waits for a token that $cause is logging out already") {
			Pkcs11SessionCache().shouldWaitForSessionDroppedBy(drop)
		}
	}

	mapOf<String, suspend Pkcs11SessionCache.(Pkcs11SessionCache.CachedSession) -> Unit>(
		"an invalidation" to { put("t1", it); invalidate("t1") },
		"a session put in the place of its own" to { put("t1", it); put("t1", session(mockk(relaxed = true))) },
		"a put that came after its logout" to { put("t1", it, generation = -1) },
	).forEach { (cause, drop) ->
		test("close waits for a token that $cause is about to log out") {
			val aboutToStart = CountDownLatch(1)
			val closed = CountDownLatch(1)
			val loggedOut = AtomicBoolean()
			val token = mockk<AbstractSignatureTokenConnection> { every { close() } answers { loggedOut.set(true) } }
			val cache = Pkcs11SessionCache(startThread = { logout ->
				if (aboutToStart.count > 0) {
					aboutToStart.countDown()
					closed.await(500, TimeUnit.MILLISECONDS)
				}
				thread(isDaemon = true, block = logout)
			})

			val dropping = launch(Dispatchers.IO) { cache.drop(session(token)) }
			withContext(Dispatchers.IO) { aboutToStart.await(5, TimeUnit.SECONDS) } shouldBe true
			cache.close()
			val loggedOutByThen = loggedOut.get()
			closed.countDown()
			dropping.join()

			loggedOutByThen shouldBe true
		}
	}

	test("close waits for a token that its idle countdown is logging out already") {
		Pkcs11SessionCache(idleTimeout = 1.milliseconds).shouldWaitForSessionDroppedBy { put("t1", it) }
	}

	test("close waits no longer than its timeout for a token that does not answer, and logs that it left it") {
		val answer = CountDownLatch(1)
		val token = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
		val cache = Pkcs11SessionCache(closeTimeout = 200.milliseconds)
		cache.put("t1", session(token))

		try {
			val warnings = warningsOf {
				val closer = thread { cache.close() }
				closer.join(5_000)
				closer.isAlive shouldBe false
			}

			warnings.single().formattedMessage shouldContain "took longer than 200ms"
			cache.get("t1").shouldBeNull()
		} finally {
			answer.countDown()
		}
	}

	test("close waits no longer than its timeout however often its thread is interrupted meanwhile") {
		val begun = CountDownLatch(1)
		val answer = CountDownLatch(1)
		val token = mockk<AbstractSignatureTokenConnection> {
			every { close() } answers {
				begun.countDown()
				answer.await()
			}
		}
		val cache = Pkcs11SessionCache(closeTimeout = 300.milliseconds)
		cache.put("t1", session(token))

		try {
			val warnings = warningsOf {
				val closer = thread { cache.close() }
				begun.await(5, TimeUnit.SECONDS) shouldBe true
				repeat(500) {
					closer.interrupt()
					closer.join(10)
				}
				closer.isAlive shouldBe false
			}

			warnings.single().formattedMessage shouldContain "took longer than 300ms"
		} finally {
			answer.countDown()
		}
	}

	test("close does not wait for the tokens to log out when its timeout is zero, and logs that it left them") {
		val answer = CountDownLatch(1)
		val token = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
		val cache = Pkcs11SessionCache(closeTimeout = Duration.ZERO)
		cache.put("t1", session(token))

		try {
			val warnings = warningsOf {
				val closer = thread { cache.close() }
				closer.join(5_000)
				closer.isAlive shouldBe false
			}

			warnings.single().formattedMessage shouldContain "took longer than 0s"
		} finally {
			answer.countDown()
		}
	}

	test("close logs the other tokens out while one does not answer, and logs how many it left") {
		val answer = CountDownLatch(1)
		val hanging = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
		val others = List(2) { mockk<AbstractSignatureTokenConnection>(relaxed = true) }
		val cache = Pkcs11SessionCache(closeTimeout = 2.seconds)
		cache.put("hanging", session(hanging))
		others.forEachIndexed { index, token -> cache.put("other-$index", session(token)) }

		try {
			val warnings = warningsOf { cache.close() }

			others.forEach { token -> verify(exactly = 1) { token.close() } }
			warnings.single().formattedMessage shouldContain "Logging out 1 of 3 PKCS#11 token(s)"
		} finally {
			answer.countDown()
		}
	}

	test("close waits for all the tokens within one timeout, not one for each") {
		val answer = CountDownLatch(1)
		val cache = Pkcs11SessionCache(closeTimeout = 500.milliseconds)
		repeat(20) { index ->
			cache.put("t$index", session(mockk { every { close() } answers { answer.await() } }))
		}

		try {
			val warnings = warningsOf {
				val closer = thread { cache.close() }
				closer.join(5_000)
				closer.isAlive shouldBe false
			}

			warnings.single().formattedMessage shouldContain "Logging out 20 of 20 PKCS#11 token(s)"
		} finally {
			answer.countDown()
		}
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

	test("closes a session that has gone unused only once whoever uses its token gives back the token's lock") {
		runTest {
			val locks = Pkcs11TokenLocks()
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope, tokenLocks = locks)
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))
			val lease = locks.acquire("t1")

			pass(1.hours)
			verify(exactly = 0) { token.close() }

			lease.release()
			runCurrent()
			verify(exactly = 1) { token.close() }
			locks.withLock("t1") { cache.get("t1").shouldBeNull() }
		}
	}

	test("keeps a session used again while its countdown waits for the token's lock, and counts from that use") {
		runTest {
			val locks = Pkcs11TokenLocks()
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope, tokenLocks = locks)
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))
			val lease = locks.acquire("t1")
			pass(6.minutes)

			cache.get("t1") shouldBe session(token)
			lease.release()
			pass(5.minutes - 1.milliseconds)
			verify(exactly = 0) { token.close() }

			pass(1.milliseconds)
			verify(exactly = 1) { token.close() }
		}
	}

	listOf<Pair<String, suspend (Pkcs11SessionCache) -> Unit>>(
		"it keeps" to {},
		"that a rescan dropped" to { it.invalidateAll() },
	).forEach { (kind, prepare) ->
		test("closing the cache closes a session $kind without waiting for whoever holds the lock of its token") {
			val locks = Pkcs11TokenLocks()
			val cache = Pkcs11SessionCache(tokenLocks = locks)
			val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(token))
			locks.acquire("t1")
			prepare(cache)

			val closing = CoroutineScope(Dispatchers.IO).async { cache.close() }
			withTimeout(20.seconds) { closing.await() }

			verify(exactly = 1) { token.close() }
		}
	}

	test("invalidateAll hands out no session any more, but closes one only once its token's lock is given back") {
		runTest {
			val locks = Pkcs11TokenLocks()
			val cache = Pkcs11SessionCache(scope = backgroundScope, tokenLocks = locks)
			val used = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val other = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("used", session(used))
			cache.put("other", session(other))
			val lease = locks.acquire("used")
			cache.borrow("used")

			val closing = List(2) { cache.invalidateAll() }
			pass(1.hours)

			cache.get("used").shouldBeNull()
			cache.borrow("used").shouldBeNull()
			cache.isHanging("used") shouldBe false
			verify(exactly = 0) { used.close() }
			verify(exactly = 1) { other.close() }

			cache.release("used", used)
			lease.release()
			closing.joinAll()
			verify(exactly = 1) { used.close() }
		}
	}

	test("a login that gets the token's lock first closes the session a rescan dropped, and its own one stays") {
		runTest {
			val locks = Pkcs11TokenLocks()
			val cache = Pkcs11SessionCache(scope = backgroundScope, tokenLocks = locks)
			val dropped = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			val fresh = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			cache.put("t1", session(dropped))
			val lease = locks.acquire("t1")
			val closing = cache.invalidateAll()

			cache.readyForLogin("t1") shouldBe true
			verify(exactly = 1) { dropped.close() }
			cache.put("t1", session(fresh), cache.generation("t1"))
			lease.release()
			closing.join()

			cache.get("t1") shouldBe session(fresh)
			verify(exactly = 0) { fresh.close() }
		}
	}

	mapOf<String, suspend Pkcs11SessionCache.() -> Unit>(
		"an invalidation" to { invalidate("t1") },
		"the closing of every session" to { invalidateAll().join() },
		"a put in the place of its session" to { put("t1", session(mockk(relaxed = true))) },
	).forEach { (cause, drop) ->
		test("$cause waits for a token that hangs no longer than the timeout, and no login may follow until it ends") {
			val answer = CountDownLatch(1)
			val hanging = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
			val cache = Pkcs11SessionCache(closeTimeout = 200.milliseconds)
			cache.put("t1", session(hanging))

			try {
				val warnings = warningsOf {
					val dropping = thread { runBlocking { cache.drop() } }
					dropping.join(5_000)
					dropping.isAlive shouldBe false
				}

				warnings.single().formattedMessage shouldContain "Logging out [t1] took longer than 200ms"
				cache.isHanging("t1") shouldBe true
				cache.readyForLogin("t1") shouldBe false
				cache.isHanging("t2") shouldBe false
				cache.readyForLogin("t2") shouldBe true
			} finally {
				answer.countDown()
			}
			eventually(5.seconds) { cache.readyForLogin("t1") shouldBe true }
			cache.isHanging("t1") shouldBe false
		}
	}

	test("a token whose session is still closing does not hang while it has time left, nor when it then closes") {
		val answer = CountDownLatch(1)
		val slow = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
		val cache = Pkcs11SessionCache(closeTimeout = 20.seconds)
		cache.put("t1", session(slow))
		cache.invalidateAll()
		verify(timeout = 5_000) { slow.close() }

		val hanging = async(start = CoroutineStart.UNDISPATCHED) { cache.isHanging("t1") }
		val answeredAtOnce = hanging.isCompleted
		answer.countDown()

		answeredAtOnce shouldBe false
		withTimeout(10.seconds) { hanging.await() } shouldBe false
	}

	test("a token whose idle session does not finish closing gives the token's lock back all the same") {
		val answer = CountDownLatch(1)
		val hanging = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
		val locks = Pkcs11TokenLocks()
		val cache = Pkcs11SessionCache(1.milliseconds, closeTimeout = 100.milliseconds, tokenLocks = locks)
		cache.put("t1", session(hanging))
		verify(timeout = 5_000) { hanging.close() }

		try {
			withTimeout(10.seconds) { locks.withLock("t1") { cache.readyForLogin("t1") } } shouldBe false
		} finally {
			answer.countDown()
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
			cache.invalidateAll().join()
			countdowns() shouldBe 0

			cache.put("t4", session(mockk(relaxed = true)))
			cache.close()
			countdowns() shouldBe 0
		}
	}
})
