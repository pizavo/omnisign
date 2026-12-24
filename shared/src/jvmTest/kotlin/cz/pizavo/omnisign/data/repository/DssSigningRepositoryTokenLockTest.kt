package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.DssTokenService
import cz.pizavo.omnisign.data.service.FakePkcs11Token
import cz.pizavo.omnisign.data.service.Pkcs11CandidateCollector
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.TimestampDataLoader
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies that whatever uses one PKCS#11 token in this process takes turns, as closing a connection to the token logs
 * it out for all of them: a signature is not logged out by another signature, a listing or an unlock that uses the same
 * token meanwhile, whether it opened the token itself or signs with a session unlocked before. Signatures on different
 * tokens do not wait for each other, and neither a timestamp being fetched nor an open PIN dialog holds the token up.
 * A connection that is being closed does: nobody else gets one to the token before the close has ended.
 * The token is free again however a signature ends: signed, refused, failed, stopped by a JVM error or cancelled.
 *
 * The [DssTokenService] is a real one that opens [FakePkcs11Token]s, whose login counts for every connection to them,
 * and the timestamps come from a timestamp authority on the loopback interface. An operation is held up at a gate in a
 * call it makes, and one that has to wait for it is started undispatched: it runs in the test's own thread until it
 * waits or has ended, so no test depends on how long anything takes. The time limits only end a test that would hang.
 */
class DssSigningRepositoryTokenLockTest : FunSpec({

	timeout = 60_000

	val card = TokenInfo(
		id = "pkcs11-LOCK", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)
	val otherCard = card.copy(id = "pkcs11-OTHER", name = "Other card", pkcs11SlotId = 2L)

	val tsa = LocalTestTsa.start(
		DssSigningRepositoryTokenLockTest::class.java.getResourceAsStream("/e2e/tsa.test.p12")!!.use { it.readBytes() },
	)
	afterSpec { tsa.close() }
	val trustStore = FileTrustStore(tempdir().toPath())
	val dssLogger = LoggerFactory.getLogger("eu.europa.esig.dss.token.FakeToken")
	val failures = listOf(IllegalStateException("CKR_DEVICE_REMOVED"), NoClassDefFoundError("jdk/net/Sockets"))

	/**
	 * Holds up the first call to [pass], until the test opens the gate or 20 seconds have gone by.
	 */
	class Gate {
		private val first = AtomicBoolean(true)
		private val opened = CountDownLatch(1)

		/** Completed once the first call has reached the gate. */
		val reached = CompletableDeferred<Unit>()

		/** Wait for the gate to open, on the first call only. */
		fun pass() {
			if (!first.compareAndSet(true, false)) return
			reached.complete(Unit)
			check(opened.await(20, TimeUnit.SECONDS)) { "The gate was never opened" }
		}

		/** Let the call that waits at the gate go on. */
		fun open() = opened.countDown()
	}

	/**
	 * A signing repository and a token service that share their locks and sessions, over [tokens], the only ones
	 * discovery finds. [storedPin] is the PIN stored for each, [dialog] answers a PIN prompt, [atTimestamp] runs
	 * before each timestamp request, and [cache] takes the place of a session cache of their own.
	 */
	class Signing(
		private val tokens: Map<TokenInfo, FakePkcs11Token>,
		storedPin: String? = "1234",
		dialog: () -> String? = { null },
		atTimestamp: () -> Unit = {},
		cache: Pkcs11SessionCache? = null,
	) {
		private val locks = Pkcs11TokenLocks()

		/** The sessions of the tokens unlocked beforehand. */
		val sessions = cache ?: Pkcs11SessionCache(tokenLocks = locks)

		private val config = mockk<ConfigRepository> {
			coEvery { getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(
					defaultHashAlgorithm = HashAlgorithm.SHA256,
					defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
					timestampServer = TimestampServerConfig(url = tsa.url),
				),
			)
		}
		private val credentialStore = mockk<CredentialStore> {
			every { getPassword(any(), any()) } returns storedPin?.sensitive()
		}
		private val dssTokenService = DssTokenService(
			mockk<PasswordCallback> { every { requestPassword(any(), any()) } answers { dialog()?.sensitive() } },
			pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
			probeCache = mockk { every { probeLibrary(any()) } returns listOf(mockk()) },
			candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
			prober = mockk(relaxed = true),
			configRepository = config,
			sessionCache = sessions,
			tokenLocks = locks,
			openPkcs11Token = { tokenInfo, callback ->
				tokens.entries.single { it.key.id == tokenInfo.id }.value.connect(callback)
			},
		)

		/** The token service, which discovers no token of this machine. */
		val tokenService = object : TokenService by dssTokenService {
			override suspend fun discoverTokens(): OperationResult<List<TokenInfo>> = tokens.keys.toList().right()
		}

		private val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true) {
			every { buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
			every { buildSigningCertificateVerifier(any(), any(), any()) } answers {
				CertificateVerifierResult(CommonCertificateVerifier())
			}
			every { buildTspSource(any()) } answers {
				val loader = object : TimestampDataLoader() {
					override fun post(url: String, content: ByteArray): ByteArray {
						atTimestamp()
						return super.post(url, content)
					}
				}
				OnlineTSPSource(firstArg<TimestampServerConfig>().url).apply { setDataLoader(loader) }
			}
		}

		/** The repository under test. */
		val repository = DssSigningRepository(
			tokenService, config, credentialStore, dssServiceFactory,
			AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			trustStore, DocumentInputErrorDetector(), sessions, SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), locks, signingKeyCheckerAt(),
		)

		/**
		 * Sign a one-page PDF at [level] with the key of [on], or with one named [alias], which the token may lack,
		 * and with the algorithm [encryption] rather than the key's own when it is given.
		 */
		suspend fun sign(
			on: TokenInfo = card,
			level: SignatureLevel = SignatureLevel.PADES_BASELINE_B,
			alias: String = pkcs11CertAlias(tokens.getValue(on).certificate, on),
			encryption: EncryptionAlgorithm? = null,
		): OperationResult<SigningResult> {
			val pdf = ByteArrayOutputStream()
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(pdf)
			}
			return repository.signDocument(
				SigningParameters(
					inputBytes = pdf.toByteArray(),
					inputName = "input.pdf",
					certificateAlias = alias,
					certificateSlotId = on.pkcs11SlotId,
					signatureLevel = level,
					encryptionAlgorithm = encryption,
				),
			)
		}

		/** Whether nobody holds the lock of [card], which is when taking it does not wait. */
		suspend fun isFree(): Boolean = coroutineScope {
			val taking = launch(start = CoroutineStart.UNDISPATCHED) { locks.withLock(card.id) {} }
			taking.isCompleted.also { taking.cancel() }
		}
	}

	/** Run [action] on another thread than the test's. */
	fun <T> CoroutineScope.background(action: suspend () -> T): Deferred<T> = async(Dispatchers.IO) { action() }

	/** Run [action] in the test's thread until it first waits or has ended, and on another one from then on. */
	fun <T> CoroutineScope.untilItWaits(action: suspend () -> T): Deferred<T> =
		async(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { action() }

	test("two signatures on one token at the same time both succeed, the second logging in once the first has signed") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token))

		val first = background { signing.sign() }
		gate.reached.await()
		val second = untilItWaits { signing.sign() }
		gate.open()

		first.await().shouldBeRight()
		second.await().shouldBeRight()
		token.logins shouldBe listOf("1234", "1234")
		token.openConnections.get() shouldBe 0
	}

	test("a signature with an unlocked session is not logged out by one for a certificate the session lacks") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token))
		signing.tokenService.loadCertificates(card, "1234".sensitive()).shouldBeRight()

		val first = background { signing.sign() }
		gate.reached.await()
		val second = untilItWaits { signing.sign(alias = "Nobody-1@${card.id}") }
		gate.open()

		first.await().shouldBeRight()
		second.await().shouldBeLeft()
		token.openConnections.get() shouldBe 0
	}

	test("a listing with a stored PIN does not log out a signature that has opened the token") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token))

		val signature = background { signing.sign() }
		gate.reached.await()
		val listing = async(Dispatchers.Unconfined) { signing.repository.listAvailableCertificates() }
		gate.open()

		signature.await().shouldBeRight()
		listing.await().shouldBeRight().certificates.map { it.alias } shouldBe
			listOf(pkcs11CertAlias(token.certificate, card))
		token.openConnections.get() shouldBe 0
	}

	test("a rescan does not log out a signature that uses an unlocked session, and closes the session after it") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token))
		signing.tokenService.loadCertificates(card, "1234".sensitive()).shouldBeRight()

		val signature = background { signing.sign() }
		gate.reached.await()
		val closing = signing.sessions.invalidateAll()
		val closedMeanwhile = withTimeoutOrNull(500.milliseconds) { closing.join() }
		gate.open()

		signature.await().shouldBeRight()
		closedMeanwhile.shouldBeNull()
		closing.join()
		token.openConnections.get() shouldBe 0
	}

	test("an unlock that arrives while a signature uses the token waits for it, and its session is kept") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token))

		val signature = background { signing.sign() }
		gate.reached.await()
		val unlock = untilItWaits { signing.tokenService.loadCertificates(card, "1234".sensitive()) }
		gate.open()

		signature.await().shouldBeRight()
		unlock.await().shouldBeRight()
		signing.sessions.get(card.id).shouldNotBeNull()
		signing.sign().shouldBeRight()
		token.logins shouldBe listOf("1234", "1234")
	}

	listOf<Triple<String, String, suspend (Signing) -> Unit>>(
		Triple("that has signed", "1234") { it.sign().shouldBeRight() },
		Triple("that found no key", "1234") { it.sign(alias = "Nobody-1@${card.id}").shouldBeLeft() },
		Triple("whose PIN was refused", "0000") { it.sign().shouldBeLeft() },
	).forEach { (ending, storedPin, sign) ->
		test("an unlock gets no connection to the token while a signature $ending is closing its own") {
			val token = FakePkcs11Token()
			val gate = Gate()
			token.atClose = gate::pass
			val signing = Signing(mapOf(card to token), storedPin = storedPin)

			val signature = background { sign(signing) }
			gate.reached.await()
			val unlock = untilItWaits { signing.tokenService.loadCertificates(card, "1234".sensitive()) }
			val connectionsWhileClosing = token.openConnections.get()
			gate.open()

			signature.await()
			unlock.await().shouldBeRight()
			connectionsWhileClosing shouldBe 1
			signing.sign().shouldBeRight()
			token.logins shouldBe listOf(storedPin, "1234")
		}
	}

	test("a signature that arrives while the token is being unlocked waits, and signs with the unlocked session") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atPinRequest = gate::pass
		val signing = Signing(mapOf(card to token))

		val unlock = background { signing.tokenService.loadCertificates(card, "1234".sensitive()) }
		gate.reached.await()
		val signature = untilItWaits { signing.sign() }
		gate.open()

		unlock.await().shouldBeRight()
		signature.await().shouldBeRight()
		token.logins shouldBe listOf("1234")
		signing.sessions.get(card.id).shouldNotBeNull()
	}

	test("a listing that arrives while the token is being unlocked waits, and lists the unlocked session") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atPinRequest = gate::pass
		val signing = Signing(mapOf(card to token))

		val unlock = background { signing.tokenService.loadCertificates(card, "1234".sensitive()) }
		gate.reached.await()
		val listing = untilItWaits { signing.tokenService.loadCertificatesSilent(card, "1234".sensitive()) }
		gate.open()

		unlock.await().shouldBeRight()
		listing.await().shouldBeRight().map { it.alias } shouldBe listOf(pkcs11CertAlias(token.certificate, card))
		token.logins shouldBe listOf("1234")
		signing.sessions.get(card.id).shouldNotBeNull()
	}

	test("a signature does not wait for one on another token") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token, otherCard to FakePkcs11Token()))

		val first = background { signing.sign() }
		gate.reached.await()
		background { signing.sign(on = otherCard) }.await().shouldBeRight()
		val firstEnded = first.isCompleted
		gate.open()

		first.await().shouldBeRight()
		firstEnded shouldBe false
	}

	test("a signature does not wait for the PIN dialog that another one for the same token has open") {
		val token = FakePkcs11Token()
		val gate = Gate()
		val dialog = {
			gate.pass()
			"1234"
		}
		val signing = Signing(mapOf(card to token), storedPin = null, dialog = dialog)

		val asking = background { signing.sign() }
		gate.reached.await()
		background { signing.sign() }.await().shouldBeRight()
		gate.open()

		asking.await().shouldBeRight()
	}

	test("a signature cancelled while it waits for the token ends cancelled, and the one it waited for succeeds") {
		val token = FakePkcs11Token()
		val gate = Gate()
		token.atSign = gate::pass
		val signing = Signing(mapOf(card to token))

		val first = background { signing.sign() }
		gate.reached.await()
		val second = untilItWaits { signing.sign() }
		second.cancelAndJoin()
		val freeAfterCancellation = signing.isFree()
		gate.open()

		first.await().shouldBeRight()
		second.isCancelled shouldBe true
		freeAfterCancellation shouldBe false
		signing.isFree() shouldBe true
		token.logins shouldBe listOf("1234")
	}

	listOf(false, true).forEach { unlocked ->
		val how = if (unlocked) "with an unlocked session" else "with a login of its own"

		/** A repository for [token], which is unlocked beforehand when the signature is to use such a session. */
		suspend fun signingWith(token: FakePkcs11Token, atTimestamp: () -> Unit = {}) =
			Signing(mapOf(card to token), atTimestamp = atTimestamp).also {
				if (unlocked) it.tokenService.loadCertificates(card, "1234".sensitive()).shouldBeRight()
			}

		test("a signature made $how gives the token back before its timestamp is fetched") {
			val token = FakePkcs11Token()
			val gate = Gate()
			val signing = signingWith(token, atTimestamp = gate::pass)

			val timestamped = background { signing.sign(level = SignatureLevel.PADES_BASELINE_T) }
			gate.reached.await()
			val connectionsAtTimestamp = token.openConnections.get()
			background { signing.sign() }.await().shouldBeRight()
			gate.open()

			timestamped.await().shouldBeRight().signatureLevel shouldBe SignatureLevel.PADES_BASELINE_T.name
			connectionsAtTimestamp shouldBe if (unlocked) 1 else 0
		}

		test("the token is free again once a signature $how has succeeded") {
			val signing = signingWith(FakePkcs11Token())

			signing.sign().shouldBeRight()

			signing.isFree() shouldBe true
		}

		test("the token is free again once a signature $how was refused for its algorithm") {
			val signing = signingWith(FakePkcs11Token())

			signing.sign(encryption = EncryptionAlgorithm.RSA).shouldBeLeft()

			signing.isFree() shouldBe true
		}

		test("the token is free again once a signature $how found no key") {
			val signing = signingWith(FakePkcs11Token())

			signing.sign(alias = "Nobody-1@${card.id}").shouldBeLeft()

			signing.isFree() shouldBe true
		}

		failures.forEach { failure ->
			test("the token is free again once ${failure::class.simpleName} ended a signature $how") {
				val token = FakePkcs11Token()
				token.atSign = { throw failure }
				val signing = signingWith(token)

				signing.sign().shouldBeLeft()

				signing.isFree() shouldBe true
				token.openConnections.get() shouldBe 0
			}
		}

		test("the token is free again once a signature $how was cancelled while it signs") {
			val token = FakePkcs11Token()
			val signing = signingWith(token)
			lateinit var signature: Job
			var outcome: OperationResult<SigningResult>? = null
			token.atSign = { signature.cancel() }

			signature = launch(start = CoroutineStart.LAZY) { outcome = signing.sign() }
			signature.join()

			outcome.shouldBeNull()
			signing.isFree() shouldBe true
			token.openConnections.get() shouldBe if (unlocked) 1 else 0
		}
	}

	failures.forEach { failure ->
		test("the token is free again once ${failure::class.simpleName} ended a login, for whatever it was") {
			val token = FakePkcs11Token()
			token.atPinRequest = { throw failure }
			val signing = Signing(mapOf(card to token))

			signing.sign().shouldBeLeft()
			signing.isFree() shouldBe true
			runCatching { signing.tokenService.loadCertificates(card, "1234".sensitive()) }
			signing.isFree() shouldBe true
			runCatching { signing.tokenService.loadCertificatesSilent(card, "1234".sensitive()) }
			signing.isFree() shouldBe true
			token.openConnections.get() shouldBe 0
		}
	}

	test("what DSS warns of before and after the token is given back is reported, even when the thread changes there") {
		Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { otherThread ->
			val token = FakePkcs11Token()
			token.atSign = { dssLogger.warn("before the token was given back") }
			val sessions = mockk<Pkcs11SessionCache> {
				coEvery { borrow(any()) } returns null
				coEvery { readyForLogin(any()) } returns true
				coEvery { invalidate(any()) } coAnswers { withContext(otherThread) {} }
			}
			val signing = Signing(
				mapOf(card to token),
				atTimestamp = { dssLogger.warn("after the token was given back") },
				cache = sessions,
			)

			val signed = withContext(Dispatchers.Unconfined) { signing.sign(level = SignatureLevel.PADES_BASELINE_T) }

			signed.shouldBeRight().rawWarnings shouldContainAll
				listOf("before the token was given back", "after the token was given back")
		}
	}
})
