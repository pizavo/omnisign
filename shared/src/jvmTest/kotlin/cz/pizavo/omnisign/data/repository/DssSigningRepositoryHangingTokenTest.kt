package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.TokenListingAccess
import cz.pizavo.omnisign.data.service.TokenListingLimit
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.security.auth.login.FailedLoginException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies that a PKCS#11 token that hangs keeps [DssSigningRepository] from listing neither the certificates of the
 * other tokens nor from ending: a listing that does not end is given up, whether the PIN was stored or typed, and a
 * token whose session is still closing is not asked at all. Either way a warning names the token and says that it does
 * not answer. The token is not reported as locked, so nobody is asked for its PIN, neither by an unlock nor by a
 * signature, and a stored PIN that it refuses only after its listing was given up is not submitted to it again. The
 * same goes for a certificate store of the system, while the time in which the user types a PIN never counts. A PIN is
 * not asked for again while the listing with the one typed before hangs.
 *
 * The [TokenService] is a mock whose listing of the hanging token ignores its cancellation, as a call into a PKCS#11
 * library does. No time limit of a test can end such a listing, so it fails by itself after ten seconds.
 */
class DssSigningRepositoryHangingTokenTest : FunSpec({

	timeout = 30_000

	val hanging = TokenInfo(
		id = "pkcs11-HANG", name = "Hanging card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
	)
	val other = hanging.copy(id = "pkcs11-OTHER", name = "Other card", pkcs11SlotId = 1L)
	val otherCertificate = CertificateEntry(
		alias = "User-7@pkcs11-OTHER", subjectDN = "CN=User", issuerDN = "CN=CA", serialNumber = "7",
		validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2027-01-01T00:00:00Z"),
		keyUsages = listOf("nonRepudiation"), tokenInfo = other, pkcs11SlotId = 1L,
	)
	val notAnswering = SigningError.tokenNotAnswering(hanging.name)
	val warning = TokenDiscoveryWarning(hanging.id, hanging.name, notAnswering.text)
	val pin = "1234".sensitive()
	val trustStore = FileTrustStore(tempdir().toPath())

	lateinit var tokenService: TokenService
	lateinit var sessions: Pkcs11SessionCache
	var storedPin = true

	beforeTest {
		storedPin = true
		sessions = Pkcs11SessionCache(closeTimeout = 100.milliseconds)
		tokenService = mockk()
		coEvery { tokenService.discoverTokens() } returns listOf(hanging, other).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.loadCertificatesSilent(other, pin) } returns listOf(otherCertificate).right()
		coEvery { tokenService.listCertificatesNoLogin(any()) } returns emptyList<CertificateEntry>().right()
		coEvery { tokenService.hasOwnPinPad(any()) } returns false
		coEvery { tokenService.requestPin(any()) } returns pin
	}

	/** A repository that lists under [limit], which gives up on a token or a store after 200 milliseconds. */
	fun repository(
		limit: TokenListingLimit<List<CertificateEntry>?> = TokenListingLimit(200.milliseconds, 200.milliseconds),
	) = DssSigningRepository(
		tokenService, mockk { coEvery { getCurrentConfig() } returns AppConfig(global = GlobalConfig()) },
		mockk<CredentialStore> { every { getPassword(any(), any()) } answers { pin.takeIf { storedPin } } },
		mockk(relaxed = true), AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(), trustStore,
		DocumentInputErrorDetector(), sessions, SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
		limit,
	)

	/** Wait for [answer], ignoring a cancellation as a call into a library does, and fail after ten seconds. */
	suspend fun <T : Any> hangUntil(answer: CompletableDeferred<T>): T =
		withContext(NonCancellable) { withTimeoutOrNull(10.seconds) { answer.await() } } ?: error("Nothing answered")

	/** Close a session of the hanging token, which does not finish closing before [answer] is counted down. */
	suspend fun closeWithoutEnd(answer: CountDownLatch) {
		val connection = mockk<AbstractSignatureTokenConnection> {
			every { close() } answers { answer.await(20, TimeUnit.SECONDS) }
		}
		sessions.put(hanging.id, Pkcs11SessionCache.CachedSession(connection, emptyList()))
		sessions.invalidate(hanging.id)
	}

	/** What the listing of all tokens finds, which asks for the PIN of every token it reports as locked. */
	suspend fun DssSigningRepository.list(): CertificateDiscoveryResult =
		withTimeout(20.seconds) { listAvailableCertificates(promptForLocked = true) }.shouldBeRight()

	/** Verify that [listing] holds the certificate of the other token, and only a warning for the hanging one. */
	fun shouldWarnOfHangingToken(listing: CertificateDiscoveryResult) {
		listing.certificates.map { it.alias } shouldBe listOf(otherCertificate.alias)
		listing.tokenWarnings shouldBe listOf(warning)
		listing.lockedTokens.shouldBeEmpty()
	}

	test("a token whose listing with its stored PIN never ends is named in a warning, and the others are listed") {
		val answer = CompletableDeferred<OperationResult<List<CertificateEntry>>>()
		coEvery { tokenService.loadCertificatesSilent(hanging, pin) } coAnswers {
			hangUntil(answer)
		}
		val repository = repository()

		try {
			repeat(2) { shouldWarnOfHangingToken(repository.list()) }

			coVerify(exactly = 1) { tokenService.loadCertificatesSilent(hanging, pin) }
			coVerify(exactly = 0) { tokenService.loadCertificates(any(), any()) }
		} finally {
			answer.complete(notAnswering.left())
		}
	}

	test("a token that the token service does not log in to, as it does not answer, is named in a warning") {
		coEvery { tokenService.loadCertificatesSilent(hanging, pin) } returns notAnswering.left()

		shouldWarnOfHangingToken(repository().list())
	}

	listOf(true, false).forEach { pinIsStored ->
		val how = if (pinIsStored) "with" else "without"

		test("a token $how a stored PIN whose session does not finish closing is not asked, and named in a warning") {
			val answer = CountDownLatch(1)
			closeWithoutEnd(answer)
			storedPin = pinIsStored
			coEvery { tokenService.listCertificatesNoLogin(other) } returns listOf(otherCertificate).right()

			try {
				shouldWarnOfHangingToken(repository().list())

				coVerify(exactly = 0) { tokenService.loadCertificatesSilent(hanging, any()) }
				coVerify(exactly = 0) { tokenService.listCertificatesNoLogin(hanging) }
			} finally {
				answer.countDown()
			}
		}
	}

	test("a stored PIN that a token refuses only after its listing was given up is not submitted to it again") {
		val refusal = CompletableDeferred<Unit>()
		coEvery { tokenService.loadCertificatesSilent(hanging, pin) } coAnswers {
			hangUntil(refusal)
			val wrongPin = FailedLoginException().apply { initCause(Exception("CKR_PIN_INCORRECT")) }
			val cause = DSSException("Bad password for PKCS11", IOException("load failed", wrongPin))
			SigningError.loadCertificatesFromTokenFailed(hanging.name, cause.message, cause).left()
		}
		val repository = repository()
		shouldWarnOfHangingToken(repository.list())

		refusal.complete(Unit)

		eventually(5.seconds) {
			val listing = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()
			listing.lockedTokens.map { it.tokenId } shouldBe listOf(hanging.id)
			listing.tokenWarnings.shouldBeEmpty()
		}
		coVerify(exactly = 1) { tokenService.loadCertificatesSilent(hanging, pin) }
	}

	test("a store of the system whose listing never ends is named in a warning that fits it, and tokens are listed") {
		val store = TokenInfo("windows-my", "Windows Certificate Store (MY)", TokenType.WINDOWS_MY, requiresPin = false)
		val answer = CompletableDeferred<OperationResult<List<CertificateEntry>>>()
		coEvery { tokenService.discoverTokens() } returns listOf(store, other).right()
		coEvery { tokenService.loadCertificatesSilent(store, null) } coAnswers {
			hangUntil(answer)
		}
		val repository = repository()

		try {
			repeat(2) {
				val listing = repository.list()

				listing.certificates.map { it.alias } shouldBe listOf(otherCertificate.alias)
				listing.tokenWarnings shouldBe
					listOf(TokenDiscoveryWarning(store.id, store.name, SigningError.storeNotAnswering(store.name).text))
			}
			coVerify(exactly = 1) { tokenService.loadCertificatesSilent(store, null) }
		} finally {
			answer.complete(notAnswering.left())
		}
	}

	test("a token that hangs once its PIN was typed is named in a warning, and its PIN is not asked for again") {
		val answer = CompletableDeferred<OperationResult<List<CertificateEntry>>>()
		storedPin = false
		coEvery { tokenService.loadCertificates(hanging, pin) } coAnswers {
			hangUntil(answer)
		}
		coEvery { tokenService.loadCertificates(other, pin) } returns listOf(otherCertificate).right()
		val repository = repository()

		try {
			repeat(2) { shouldWarnOfHangingToken(repository.list()) }

			coVerify(exactly = 1) { tokenService.requestPin(hanging) }
			coVerify(exactly = 1) { tokenService.loadCertificates(hanging, any()) }
			coVerify(exactly = 2) { tokenService.requestPin(other) }
		} finally {
			answer.complete(notAnswering.left())
		}
	}

	test("a token that hangs is not asked for the PIN on its own pad either, which has no limit") {
		val answer = CompletableDeferred<OperationResult<List<CertificateEntry>>>()
		coEvery { tokenService.discoverTokens() } returns listOf(hanging).right()
		coEvery { tokenService.hasOwnPinPad(hanging) } returns true
		coEvery { tokenService.loadCertificatesSilent(hanging, pin) } coAnswers {
			hangUntil(answer)
		}
		coEvery { tokenService.loadCertificates(hanging, null) } returns emptyList<CertificateEntry>().right()
		val repository = repository()

		try {
			repository.list().tokenWarnings shouldBe listOf(warning)
			storedPin = false
			repository.list().tokenWarnings shouldBe listOf(warning)
			coVerify(exactly = 0) { tokenService.loadCertificates(any(), any()) }
		} finally {
			answer.complete(notAnswering.left())
		}

		eventually(5.seconds) { repository.list().tokenWarnings.shouldBeEmpty() }
		coVerify { tokenService.loadCertificates(hanging, null) }
	}

	test("the limit learns which PIN a listing logs in with, so that searches with different ones share none") {
		val store = TokenInfo("windows-my", "Windows Certificate Store (MY)", TokenType.WINDOWS_MY, requiresPin = false)
		val listings = mutableListOf<Pair<TokenInfo, TokenListingAccess>>()
		val limit = mockk<TokenListingLimit<List<CertificateEntry>?>> {
			coEvery { awaitEarlier(any()) } returns null
			coEvery { run(any(), any(), any()) } answers {
				listings += firstArg<TokenInfo>() to secondArg<TokenListingAccess>()
				null.right()
			}
		}
		coEvery { tokenService.discoverTokens() } returns listOf(store, other).right()

		repository(limit).list()

		listings shouldContainExactlyInAnyOrder listOf(
			store to TokenListingAccess.NoPin,
			other to TokenListingAccess.StoredPin(pin),
			other to TokenListingAccess.TypedPin(pin),
		)
	}

	listOf(true, false).forEach { ownPinPad ->
		val where = if (ownPinPad) "on the token's own pad" else "in OmniSign's prompt"

		test("the time in which the user types the PIN $where does not count towards the limit of the listing") {
			storedPin = false
			coEvery { tokenService.discoverTokens() } returns listOf(other).right()
			coEvery { tokenService.hasOwnPinPad(other) } returns ownPinPad
			coEvery { tokenService.requestPin(other) } coAnswers { delay(500.milliseconds); pin }
			coEvery { tokenService.loadCertificates(other, null) } coAnswers {
				delay(500.milliseconds)
				listOf(otherCertificate).right()
			}
			coEvery { tokenService.loadCertificates(other, pin) } returns listOf(otherCertificate).right()

			val listing = repository().list()

			listing.certificates.map { it.alias } shouldBe listOf(otherCertificate.alias)
			listing.tokenWarnings.shouldBeEmpty()
			coVerify(exactly = if (ownPinPad) 0 else 1) { tokenService.requestPin(other) }
		}
	}

	test("nobody is asked for the PIN of a token whose session does not finish closing, to unlock it or to sign") {
		val answer = CountDownLatch(1)
		val repository = repository()
		storedPin = false
		repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()
		closeWithoutEnd(answer)

		try {
			repository.unlockToken(hanging.id).shouldBeLeft() shouldBe notAnswering
			repository.signDocument(
				SigningParameters(
					inputBytes = "%PDF-1.7".encodeToByteArray(), inputName = "input.pdf",
					certificateAlias = "User-7@${hanging.id}", addTimestamp = false,
				),
			).shouldBeLeft() shouldBe notAnswering

			coVerify(exactly = 0) { tokenService.requestPin(any()) }
			coVerify(exactly = 0) { tokenService.loadCertificates(any(), any()) }
			coVerify(exactly = 0) { tokenService.hasOwnPinPad(any()) }
		} finally {
			answer.countDown()
		}
	}
})
