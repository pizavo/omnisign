package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import eu.europa.esig.dss.token.PrefilledPasswordCallback
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Verifies how [DssTokenService] unlocks a PKCS#11 token: it reads the token's keys in one login with the PIN, holds
 * the logged-in session in the [Pkcs11SessionCache], lists the token again from that session without asking for a
 * PIN, and wipes its copy of the PIN once the keys are read; a token that refuses the PIN is closed, and no session
 * is held for it, nor for one whose certificates a JVM error keeps from being listed. A token whose session cannot
 * be stored is closed as well, as nothing would log it out any more, and so is one that is logged out while it is
 * being unlocked, as by a rescan. While a session is held, no other connection to the token is opened, as closing one
 * would log the token out for the held session too: a listing without prompting reads the session, and a second unlock
 * that arrives while the first one still logs in waits for it and is served from its session. An unlock cancelled
 * while it waits for that turn, or while it looks
 * for a kept session, ends cancelled and drops no session, and one cancelled before its PIN is asked for neither asks
 * for it nor lets the token ask on its own PIN pad. One cancelled while the user enters the PIN sends the token none.
 * One whose login fails once it was cancelled ends cancelled as well, with the token closed as after any failed
 * login. The token is a MockK [AbstractSignatureTokenConnection]
 * that the service opens through its token factory, which hands the test the callback the service logs in
 * with; the cancellation specs look sessions up in a MockK [Pkcs11SessionCache].
 */
class DssTokenServiceUnlockTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-UNLOCK", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/**
	 * A token service that opens [token] for every PKCS#11 token, adding the callback that gives its PIN to
	 * [callbacks], holds unlocked sessions in [cache], and asks [passwordCallback] for a PIN.
	 */
	fun service(
		token: AbstractSignatureTokenConnection,
		cache: Pkcs11SessionCache,
		callbacks: MutableList<PrefilledPasswordCallback>,
		passwordCallback: PasswordCallback = mockk(),
	) = DssTokenService(
		passwordCallback,
		sessionCache = cache,
		openPkcs11Token = { _, callback -> token.also { callbacks += callback as PrefilledPasswordCallback } },
	)

	/** A private-key entry whose certificate is a self-signed one for [commonName]. */
	fun keyOf(commonName: String): DSSPrivateKeyEntry {
		val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
		val subject = X500Name("CN=$commonName")
		val now = Clock.System.now()
		val holder = JcaX509v3CertificateBuilder(
			subject,
			BigInteger.ONE,
			Date(now.minus(1.days).toEpochMilliseconds()),
			Date(now.plus(365.days).toEpochMilliseconds()),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private))
		val certificateToken = CertificateToken(JcaX509CertificateConverter().getCertificate(holder))
		return mockk<DSSPrivateKeyEntry> { every { certificate } returns certificateToken }
	}

	test("unlocking reads the keys with the PIN, holds the session, and then wipes the PIN") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val pinsAtRead = mutableListOf<String>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } answers {
				pinsAtRead += callbacks.single().password.concatToString()
				emptyList()
			}
		}
		val cache = Pkcs11SessionCache()

		service(token, cache, callbacks).loadCertificates(card, "1234".sensitive()).shouldBeRight()

		pinsAtRead shouldBe listOf("1234")
		callbacks.single().isDestroyed shouldBe true
		cache.get(card.id)?.token shouldBe token
		verify(exactly = 0) { token.close() }
	}

	test("an unlocked token is listed again from its session, with no second login") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		val service = service(token, Pkcs11SessionCache(), callbacks)

		service.loadCertificates(card, "1234".sensitive()).shouldBeRight()
		service.loadCertificates(card, "1234".sensitive()).shouldBeRight()

		callbacks.size shouldBe 1
		verify(exactly = 1) { token.keys }
	}

	test("a token already unlocked is listed from its session with no PIN asked for, as none would be checked") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val key = keyOf("Card Holder")
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val passwordCallback = mockk<PasswordCallback> {
			every { requestPassword(any(), any()) } returns "0000".sensitive()
		}
		val service = service(token, Pkcs11SessionCache(), callbacks, passwordCallback)

		service.loadCertificates(card, "1234".sensitive()).shouldBeRight()
		val listed = service.loadCertificates(card, null).shouldBeRight()

		listed.map { it.alias } shouldBe listOf(pkcs11CertAlias(key.certificate.certificate, card))
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		callbacks.size shouldBe 1
	}

	test("an unlocked token is listed without prompting from its session, and no other connection to it is opened") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val key = keyOf("Card Holder")
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val cache = Pkcs11SessionCache()
		val service = service(token, cache, callbacks)

		service.loadCertificates(card, "1234".sensitive()).shouldBeRight()
		val listed = service.loadCertificatesSilent(card, "1234".sensitive()).shouldBeRight()

		listed.map { it.alias } shouldBe listOf(pkcs11CertAlias(key.certificate.certificate, card))
		callbacks.size shouldBe 1
		verify(exactly = 0) { token.close() }
		cache.get(card.id)?.token shouldBe token
	}

	test("a second unlock of a token waits for the first one's login and is served from its session") {
		val key = keyOf("Card Holder")
		val first = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val second = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val firstLoggingIn = CountDownLatch(1)
		val firstMayFinish = CountDownLatch(1)
		val secondOpened = CountDownLatch(1)
		val opened = AtomicInteger()
		val cache = Pkcs11SessionCache()
		val service = DssTokenService(
			mockk<PasswordCallback>(),
			sessionCache = cache,
			openPkcs11Token = { _, _ ->
				if (opened.incrementAndGet() == 1) {
					firstLoggingIn.countDown()
					firstMayFinish.await()
					first
				} else {
					secondOpened.countDown()
					second
				}
			},
		)

		val listings = try {
			val firstUnlock = async(Dispatchers.IO) { service.loadCertificates(card, "1234".sensitive()) }
			withContext(Dispatchers.IO) { firstLoggingIn.await(5, TimeUnit.SECONDS) } shouldBe true
			val secondUnlock = async(Dispatchers.IO) { service.loadCertificates(card, "1234".sensitive()) }
			withContext(Dispatchers.IO) { secondOpened.await(1, TimeUnit.SECONDS) } shouldBe false
			firstMayFinish.countDown()
			listOf(firstUnlock, secondUnlock).awaitAll()
		} finally {
			firstMayFinish.countDown()
		}

		val alias = pkcs11CertAlias(key.certificate.certificate, card)
		listings.map { listing -> listing.shouldBeRight().map { it.alias } } shouldBe List(2) { listOf(alias) }
		opened.get() shouldBe 1
		verify(exactly = 0) { first.close() }
		cache.get(card.id)?.token shouldBe first
	}

	test("an unlock cancelled while it looks for a kept session ends cancelled and drops no session") {
		val looking = CompletableDeferred<Unit>()
		var lookups = 0
		val cache = mockk<Pkcs11SessionCache>()
		coEvery { cache.get(card.id) } coAnswers {
			if (lookups++ == 0) {
				null
			} else {
				looking.complete(Unit)
				awaitCancellation()
			}
		}
		coEvery { cache.invalidate(any()) } just Runs
		val service = service(mockk(), cache, mutableListOf())
		var outcome: OperationResult<List<CertificateEntry>>? = null

		val unlocking = launch { outcome = service.loadCertificates(card, "1234".sensitive()) }
		looking.await()
		unlocking.cancelAndJoin()

		unlocking.isCancelled shouldBe true
		outcome.shouldBeNull()
		coVerify(exactly = 0) { cache.invalidate(any()) }
	}

	listOf(
		"asks for no PIN" to emptyList<CustomPkcs11Library>(),
		"does not start the token's own PIN pad" to
			listOf(CustomPkcs11Library("Pad", "/lib/opensc.so", protectedAuthenticationPath = true)),
	).forEach { (consequence, libraries) ->
		test("an unlock cancelled before its PIN is asked for ends cancelled and $consequence") {
			lateinit var unlocking: Job
			var outcome: OperationResult<List<CertificateEntry>>? = null
			val cache = mockk<Pkcs11SessionCache>(relaxed = true)
			coEvery { cache.readyForLogin(any()) } returns true
			coEvery { cache.get(card.id) } coAnswers {
				unlocking.cancel()
				null
			}
			val passwordCallback = mockk<PasswordCallback> { every { requestPassword(any(), any()) } returns null }
			val config = AppConfig(global = GlobalConfig(customPkcs11Libraries = libraries))
			val opened = AtomicInteger()
			val service = DssTokenService(
				passwordCallback,
				candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
				configRepository = mockk<ConfigRepository> { coEvery { getCurrentConfig() } returns config },
				sessionCache = cache,
				openPkcs11Token = { _, _ ->
					opened.incrementAndGet()
					mockk(relaxed = true) { every { keys } returns emptyList() }
				},
			)

			unlocking = launch(start = CoroutineStart.LAZY) { outcome = service.loadCertificates(card, null) }
			unlocking.join()

			unlocking.isCancelled shouldBe true
			outcome.shouldBeNull()
			opened.get() shouldBe 0
			verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		}
	}

	listOf(
		"closed without a PIN" to null,
		"answered with a PIN" to "1234".sensitive(),
	).forEach { (answer, pin) ->
		test("an unlock cancelled while its PIN dialog is open, then $answer, ends cancelled with no login") {
			lateinit var unlocking: Job
			var outcome: OperationResult<List<CertificateEntry>>? = null
			val passwordCallback = mockk<PasswordCallback> {
				every { requestPassword(any(), any()) } answers {
					unlocking.cancel()
					pin
				}
			}
			val cache = mockk<Pkcs11SessionCache>(relaxed = true)
			coEvery { cache.readyForLogin(any()) } returns true
			coEvery { cache.get(card.id) } returns null
			val callbacks = mutableListOf<PrefilledPasswordCallback>()
			val service = service(mockk(relaxed = true), cache, callbacks, passwordCallback)

			unlocking = launch(start = CoroutineStart.LAZY) { outcome = service.loadCertificates(card, null) }
			unlocking.join()

			unlocking.isCancelled shouldBe true
			outcome.shouldBeNull()
			callbacks.shouldBeEmpty()
			verify(exactly = 1) { passwordCallback.requestPassword(any(), any()) }
		}
	}

	test("an unlock whose login fails once it was cancelled ends cancelled, and still closes and drops the token") {
		lateinit var unlocking: Job
		var outcome: OperationResult<List<CertificateEntry>>? = null
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } answers {
				unlocking.cancel()
				throw DSSException("CKR_FUNCTION_CANCELED")
			}
		}
		val cache = mockk<Pkcs11SessionCache>(relaxed = true)
		coEvery { cache.readyForLogin(any()) } returns true
		coEvery { cache.get(card.id) } returns null
		val service = service(token, cache, mutableListOf())

		unlocking = launch(start = CoroutineStart.LAZY) {
			outcome = service.loadCertificates(card, "1234".sensitive())
		}
		unlocking.join()

		unlocking.isCancelled shouldBe true
		outcome.shouldBeNull()
		verify(exactly = 1) { token.close() }
		coVerify(exactly = 1) { cache.invalidate(card.id) }
	}

	test("an unlock cancelled while it waits for another unlock of the token ends cancelled") {
		val key = keyOf("Card Holder")
		val first = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val firstLoggingIn = CountDownLatch(1)
		val firstMayFinish = CountDownLatch(1)
		val secondLookedUp = CompletableDeferred<Unit>()
		val lookups = AtomicInteger()
		val cache = mockk<Pkcs11SessionCache>()
		coEvery { cache.get(card.id) } coAnswers {
			if (lookups.incrementAndGet() == 3) secondLookedUp.complete(Unit)
			null
		}
		coEvery { cache.readyForLogin(any()) } returns true
		coEvery { cache.generation(card.id) } returns 0L
		coEvery { cache.put(any(), any(), any()) } just Runs
		coEvery { cache.invalidate(any()) } just Runs
		val service = DssTokenService(
			mockk<PasswordCallback>(),
			sessionCache = cache,
			openPkcs11Token = { _, _ ->
				firstLoggingIn.countDown()
				firstMayFinish.await()
				first
			},
		)
		var outcome: OperationResult<List<CertificateEntry>>? = null

		try {
			val firstUnlock = async(Dispatchers.IO) { service.loadCertificates(card, "1234".sensitive()) }
			withContext(Dispatchers.IO) { firstLoggingIn.await(5, TimeUnit.SECONDS) } shouldBe true
			val waiting = launch(Dispatchers.IO) { outcome = service.loadCertificates(card, "1234".sensitive()) }
			secondLookedUp.await()
			waiting.cancelAndJoin()

			waiting.isCancelled shouldBe true
			outcome.shouldBeNull()
			firstMayFinish.countDown()
			firstUnlock.await().shouldBeRight()
			coVerify(exactly = 0) { cache.invalidate(any()) }
		} finally {
			firstMayFinish.countDown()
		}
	}

	test("an unlock keeps no session when every session is dropped while it logs in, as when a card is removed") {
		val key = keyOf("Card Holder")
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val cache = Pkcs11SessionCache()
		every { token.keys } answers {
			runBlocking { cache.invalidateAll() }
			listOf(key)
		}

		service(token, cache, mutableListOf()).loadCertificates(card, "1234".sensitive()).shouldBeRight()

		verify(exactly = 1) { token.close() }
		cache.get(card.id).shouldBeNull()
	}

	test("a token that refuses the PIN is closed, holds no session, and its PIN is wiped") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws DSSException("Bad password for PKCS11")
		}
		val cache = Pkcs11SessionCache()

		service(token, cache, callbacks).loadCertificates(card, "0000".sensitive()).shouldBeLeft().details shouldBe
			"Bad password for PKCS11"

		verify(exactly = 1) { token.close() }
		cache.get(card.id).shouldBeNull()
		callbacks.single().isDestroyed shouldBe true
	}

	test("a JVM error that stops the listing of an unlocked token closes its session, wipes its PIN and is thrown on") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val unreadable = mockk<DSSPrivateKeyEntry> {
			every { certificate } throws NoClassDefFoundError("sun/security/pkcs11/P11Key")
		}
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns listOf(unreadable)
		}
		val cache = Pkcs11SessionCache()

		shouldThrow<NoClassDefFoundError> {
			service(token, cache, callbacks).loadCertificates(card, "1234".sensitive())
		}

		verify(exactly = 1) { token.close() }
		cache.get(card.id).shouldBeNull()
		callbacks.single().isDestroyed shouldBe true
	}

	test("a token whose session cannot be stored, as no thread can count its idle time, is closed and the error thrown on") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		val withoutThreads = object : CoroutineDispatcher() {
			override fun dispatch(context: CoroutineContext, block: Runnable) =
				throw OutOfMemoryError("unable to create native thread")
		}
		val cache = Pkcs11SessionCache(
			scope = CoroutineScope(SupervisorJob() + withoutThreads + CoroutineExceptionHandler { _, _ -> })
		)

		shouldThrow<OutOfMemoryError> { service(token, cache, callbacks).loadCertificates(card, "1234".sensitive()) }

		verify(exactly = 1) { token.close() }
		cache.get(card.id).shouldBeNull()
		callbacks.single().isDestroyed shouldBe true
	}

	test("a token that cannot be closed after refusing the PIN still reports why it refused") {
		val callbacks = mutableListOf<PrefilledPasswordCallback>()
		val token = mockk<AbstractSignatureTokenConnection> {
			every { keys } throws DSSException("Bad password for PKCS11")
			every { close() } throws IllegalStateException("The provider could not be removed")
		}

		val error = service(token, Pkcs11SessionCache(), callbacks)
			.loadCertificates(card, "0000".sensitive()).shouldBeLeft()

		error.details shouldBe "Bad password for PKCS11"
		error.cause?.suppressed?.map { it.message } shouldBe listOf("The provider could not be removed")
		callbacks.single().isDestroyed shouldBe true
	}
})
