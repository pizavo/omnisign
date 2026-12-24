package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11ListingLimit
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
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
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CountDownLatch
import javax.security.auth.login.FailedLoginException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies that a PKCS#11 token that hangs keeps [DssSigningRepository] from listing neither the certificates of the
 * other tokens nor from ending: a listing with a stored PIN that does not end is given up, and a token whose session is
 * still closing is not asked at all. Either way a warning names the token and says that it does not answer. The token
 * is not reported as locked, so nobody is asked for its PIN, and a stored PIN that it refuses only after its listing
 * was given up is not submitted to it again.
 *
 * The [TokenService] is a mock whose listing of the hanging token ignores its cancellation, as a call into a PKCS#11
 * library does.
 */
class DssSigningRepositoryHangingTokenTest : FunSpec({

	timeout = 60_000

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
	}

	/** A repository that gives up on the listing of a token after 200 milliseconds. */
	fun repository() = DssSigningRepository(
		tokenService, mockk(),
		mockk<CredentialStore> { every { getPassword(any(), any()) } answers { pin.takeIf { storedPin } } },
		mockk(relaxed = true), AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(), trustStore,
		DocumentInputErrorDetector(), sessions, SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(),
		Pkcs11ListingLimit(200.milliseconds),
	)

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
			withContext(NonCancellable) { answer.await() }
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
			val connection = mockk<AbstractSignatureTokenConnection> { every { close() } answers { answer.await() } }
			sessions.put(hanging.id, Pkcs11SessionCache.CachedSession(connection, emptyList()))
			sessions.invalidate(hanging.id)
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
			withContext(NonCancellable) { refusal.await() }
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
})
