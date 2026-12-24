package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a PKCS#11 token whose unlocked session does not finish closing holds up no search for tokens, however
 * the session came to be closed: the rescan ends, [DssTokenService.discoveryRunning] goes back to `false`, and the
 * other tokens are found and can be unlocked. The token itself is not logged in to before the close has ended, as that
 * would log it out again, and says that it does not answer; once it has closed, it can be unlocked as before. A rescan
 * neither cuts off a signature that uses the token nor waits for it, and lists nothing from the session it dropped.
 *
 * The token service, the discoverer, the session cache and the invalidator are real and share what the apps make them
 * share. They work with [FakePkcs11Token]s that a mocked prober finds, so no library is loaded and no process started.
 * The time limits other than the cache's own only end a test that would hang, as does the token, which answers after
 * twenty seconds in any case.
 */
class Pkcs11HangingTokenTest : FunSpec({

	timeout = 30_000

	/**
	 * What the apps wire up around the tokens [hanging] and [other], with an unlocked session of [hanging].
	 */
	class App(val hanging: FakePkcs11Token, val other: FakePkcs11Token = FakePkcs11Token()) {
		private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
		private val libraries = mapOf("/lib/hanging.so" to "HANG", "/lib/other.so" to "OTHER")
		private val prober = mockk<Pkcs11Prober> {
			every { probeIdentities(any()) } answers {
				atProbe()
				listOf(Pkcs11TokenIdentity("Card", libraries.getValue(firstArg()), firstArg()))
			}
		}
		private val collector = mockk<Pkcs11CandidateCollector>(relaxUnitFun = true) {
			every { collectCandidates(any(), any()) } returns libraries.keys.map { it to it }
			every { candidateRank(any()) } returns 0
			every { deriveMiddlewareName(any()) } answers { firstArg() }
		}
		private val probeCache = Pkcs11ProbeCache(prober = prober)
		private val discoverer = Pkcs11Discoverer(probeCache = probeCache, candidateCollector = collector)

		/** What happens while a search probes a library. */
		var atProbe: () -> Unit = {}

		/** The locks of the tokens. */
		val locks = Pkcs11TokenLocks()

		/** The unlocked sessions, which have 200 milliseconds to close. */
		val sessions = Pkcs11SessionCache(closeTimeout = 200.milliseconds, tokenLocks = locks)

		/** What rescans, and what card events reach. */
		val invalidator = Pkcs11CacheInvalidator(
			monitor = mockk { every { events } returns MutableSharedFlow() },
			discoverer = discoverer,
			probeCache = probeCache,
			candidateCollector = collector,
			configRepository = mockk<ConfigRepository> { coEvery { getCurrentConfig() } returns AppConfig() },
			appDataPkcs11Dir = File("pkcs11"),
			sessionCache = sessions,
			scope = scope,
			candidateCacheIsCardDependent = false,
		)

		/** The token service, whose searches wait for a rescan to end. */
		val tokens = DssTokenService(
			mockk(),
			pkcs11Discoverer = discoverer,
			probeCache = probeCache,
			candidateCollector = collector,
			prober = prober,
			sessionCache = sessions,
			tokenLocks = locks,
			openPkcs11Token = { info, callback ->
				(if (info.id == "pkcs11-HANG") hanging else other).connect(callback)
			},
		)

		/** Run [action] and wait until all that it launched in the scope of the invalidator has ended. */
		suspend fun settled(action: Pkcs11CacheInvalidator.() -> Unit) {
			val before = scope.coroutineContext.job.children.toSet()
			invalidator.action()
			withTimeout(10.seconds) { (scope.coroutineContext.job.children.toSet() - before).forEach { it.join() } }
		}

		/** The PKCS#11 tokens that a search finds. */
		suspend fun search(): List<TokenInfo> =
			withTimeout(10.seconds) { tokens.discoverTokens() }.shouldBeRight().filter { it.id.startsWith("pkcs11-") }

		/** Unlock [token] with its PIN. */
		suspend fun unlock(token: TokenInfo) = tokens.loadCertificates(token, "1234".sensitive())
	}

	/**
	 * Run [action] with an [App] whose first token is unlocked and hangs from the moment its session begins to close,
	 * until the second argument is called or [action] has ended.
	 */
	suspend fun withHangingToken(action: suspend App.(token: TokenInfo, answer: () -> Unit) -> Unit) {
		val answered = CountDownLatch(1)
		val app = App(FakePkcs11Token().apply { atClose = { answered.await(20, TimeUnit.SECONDS) } })
		try {
			app.settled { rescan() }
			val token = app.search().first()
			app.unlock(token).shouldBeRight()
			app.action(token) { answered.countDown() }
		} finally {
			answered.countDown()
			app.invalidator.close()
		}
	}

	val removed = PcscEvent.CardRemoved(PcscReader(name = "Reader", cardPresent = false, atrHex = null))

	mapOf<String, Pkcs11CacheInvalidator.() -> Unit>(
		"a rescan" to { rescan() },
		"two rescans at once" to { repeat(2) { rescan() } },
		"a rescan while a card is removed" to { rescan(); handleEvent(removed) },
		"a removed card" to { handleEvent(removed) },
	).forEach { (cause, drop) ->
		test("$cause ends though a session never finishes closing, and every token is found after it") {
			withHangingToken { token, _ ->
				settled(drop)

				tokens.discoveryRunning.value shouldBe false
				val (first, second) = search()
				listOf(first.id, second.id) shouldBe listOf("pkcs11-HANG", "pkcs11-OTHER")
				unlock(second).shouldBeRight().size shouldBe 1
				sessions.get(token.id).shouldBeNull()
			}
		}
	}

	test("a rescan whose invalidator is closed meanwhile ends too, and keeps no search waiting") {
		withHangingToken { _, _ ->
			atProbe = { invalidator.close() }

			settled { rescan() }

			tokens.discoveryRunning.value shouldBe false
			search()
		}
	}

	mapOf<String, suspend App.(TokenInfo) -> OperationResult<Any>>(
		"an unlock" to { unlock(it) },
		"a listing with a stored PIN" to { tokens.loadCertificatesSilent(it, "1234".sensitive()) },
		"a signature" to { token ->
			locks.withLock(token.id) { tokens.openSigningToken(token, "1234".sensitive()) }
		},
	).forEach { (user, logIn) ->
		test("$user does not log in to a token whose session is still closing, and says that it does not answer") {
			withHangingToken { token, answer ->
				settled { rescan() }

				val refused = withTimeout(10.seconds) { logIn(token) }
				val connections = hanging.openConnections.get()
				answer()

				refused.shouldBeLeft() shouldBe SigningError.tokenNotAnswering(token.name)
				connections shouldBe 1
				hanging.logins shouldBe listOf("1234")
				eventually(5.seconds) { logIn(token).shouldBeRight() }
			}
		}
	}

	test("a token that finishes closing late can be unlocked after that, and its new session stays") {
		withHangingToken { token, answer ->
			settled { rescan() }
			unlock(token).shouldBeLeft()

			answer()
			eventually(5.seconds) { unlock(token).shouldBeRight() }

			settled { handleEvent(PcscEvent.CardInserted(PcscReader("Reader", cardPresent = true, atrHex = null))) }
			sessions.get(token.id).shouldNotBeNull()
			hanging.openConnections.get() shouldBe 1
		}
	}

	test("a rescan neither waits for a signature that uses a session nor closes the session before it has signed") {
		withHangingToken { token, answer ->
			answer()
			val signing = locks.acquire(token.id)
			val borrowed = sessions.borrow(token.id).shouldNotBeNull()

			settled { rescan() }

			search().size shouldBe 2
			sessions.get(token.id).shouldBeNull()
			hanging.openConnections.get() shouldBe 1
			sessions.release(token.id, borrowed.token)
			signing.release()
			eventually(5.seconds) { hanging.openConnections.get() shouldBe 0 }
			unlock(token).shouldBeRight()
		}
	}
})
