package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.TokenListingLimit
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.*
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.IOException
import java.security.ProviderException
import javax.security.auth.login.FailedLoginException
import javax.security.auth.login.LoginException
import kotlin.time.Instant

/**
 * Verifies that [DssSigningRepository] does not submit a stored token PIN to a slot that has refused
 * it, neither when listing certificates nor when signing, so that a stale PIN in the keychain cannot
 * use up the token's PIN retries. A token that fails to close after its refusal has refused the PIN all
 * the same, and a JVM error it closes with is logged, as the refusal it is added to is returned to
 * nobody. Only a refusal makes a signature ask for the PIN after trying the stored one: a slot that
 * accepts the stored PIN but lacks the certificate ends the signature with no certificate found, as a
 * slot without it does after a PIN the user entered. A signature cancelled while the token refuses its
 * stored PIN ends cancelled instead, and asks for none. One cancelled before a login does not start it, at
 * the token's first slot or at the certificate's own, not even with a PIN entered meanwhile. One that gets no
 * PIN, finds no certificate or fails to log in once it was cancelled ends cancelled too, and a listing cancelled
 * by then does not submit a stored PIN either.
 *
 * Each test builds its own repository, because the refusals it remembers last as long as it does. A listing logs in
 * on the thread that asks for it, so that one cancelled too late would always submit the PIN.
 */
class DssSigningRepositoryStoredPinTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-CARD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
	)
	val certificate = CertificateEntry(
		alias = "User-7@pkcs11-CARD", subjectDN = "CN=User", issuerDN = "CN=CA", serialNumber = "7",
		validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2027-01-01T00:00:00Z"),
		keyUsages = listOf("nonRepudiation"), tokenInfo = card, pkcs11SlotId = 0L,
	)
	val trustStore = FileTrustStore(tempdir().toPath())

	lateinit var tokenService: TokenService
	lateinit var credentialStore: CredentialStore
	lateinit var repository: DssSigningRepository

	beforeTest {
		tokenService = mockk()
		credentialStore = mockk(relaxed = true)
		val configRepository = mockk<ConfigRepository>()
		repository = DssSigningRepository(
			tokenService, configRepository, credentialStore, mockk(relaxed = true),
			AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
			TokenListingLimit(scope = CoroutineScope(Dispatchers.Unconfined)),
		)
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(
				defaultHashAlgorithm = HashAlgorithm.SHA256,
				defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
			)
		)
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.hasOwnPinPad(any()) } returns false
		coEvery { tokenService.listCertificatesNoLogin(any()) } returns emptyList<CertificateEntry>().right()
	}

	/**
	 * Build the exception DSS throws when the token refuses the PIN at `C_Login`.
	 */
	fun wrongPin() = DSSException("Bad password for PKCS11", IOException("load failed", FailedLoginException().apply {
		initCause(Exception("CKR_PIN_INCORRECT"))
	}))

	/**
	 * Build what [TokenService.loadCertificatesSilent] returns when the token refuses the PIN.
	 */
	fun refusedListing() =
		SigningError.loadCertificatesFromTokenFailed(card.name, details = "Bad password for PKCS11", cause = wrongPin()).left()

	/**
	 * Build the parameters of a signature with the certificate on [slotId] of the card, or on a slot the
	 * signature looks up when that is null.
	 */
	fun signingParameters(slotId: Long?) = SigningParameters(
		inputBytes = "%PDF-1.7".encodeToByteArray(),
		inputName = "input.pdf",
		certificateAlias = certificate.alias,
		certificateSlotId = slotId,
		addTimestamp = false,
	)

	/**
	 * Build a [SigningToken] whose keys are read through [connection].
	 */
	fun signingToken(connection: AbstractSignatureTokenConnection) =
		mockk<SigningToken> { every { getDssToken() } returns connection }.right()

	/**
	 * Return the class names of the exceptions the warnings of [DssSigningRepository] hold while [action] runs.
	 */
	suspend fun loggedExceptionsOf(action: suspend () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(DssSigningRepository::class.java.name) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			action()
		} finally {
			logger.detachAppender(appender)
		}
		return appender.list.filter { it.level == Level.WARN }.mapNotNull { it.throwableProxy?.className }
	}

	test("a stored PIN the token refused while listing is not submitted to it again") {
		every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } returns refusedListing()

		repeat(3) {
			val result = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()
			result.lockedTokens.map { it.tokenId } shouldBe listOf(card.id)
		}

		coVerify(exactly = 1) { tokenService.loadCertificatesSilent(card, "0000".sensitive()) }
	}

	test("a token that refused its stored PIN is listed by its public certificates") {
		every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } returns refusedListing()
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listOf(certificate).right()

		val result = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()

		result.certificates.map { it.alias } shouldBe listOf(certificate.alias)
		result.lockedTokens.shouldBeEmpty()
	}

	test("a changed stored PIN is submitted again") {
		var storedPin = "0000"
		every { credentialStore.getPassword(any(), card.id) } answers { storedPin.sensitive() }
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } returns refusedListing()
		coEvery { tokenService.loadCertificatesSilent(card, "1234".sensitive()) } returns listOf(certificate).right()

		repository.listAvailableCertificates(promptForLocked = false)
		storedPin = "1234"
		val result = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()

		result.certificates.map { it.alias } shouldBe listOf(certificate.alias)
		coVerify(exactly = 1) { tokenService.loadCertificatesSilent(card, "1234".sensitive()) }
	}

	test("a login failure other than a refused PIN does not stop the stored PIN, and the token counts as locked") {
		every { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		val deviceError = IOException("load failed", LoginException().apply { initCause(Exception("CKR_DEVICE_ERROR")) })
		coEvery { tokenService.loadCertificatesSilent(card, "1234".sensitive()) } returns
			SigningError.loadCertificatesFromTokenFailed(card.name, cause = DSSException("Device error", deviceError)).left()

		repeat(2) {
			val result = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()
			result.lockedTokens.map { it.tokenId } shouldBe listOf(card.id)
			result.tokenWarnings.shouldBeEmpty()
		}

		coVerify(exactly = 2) { tokenService.loadCertificatesSilent(card, "1234".sensitive()) }
	}

	test("concurrent listings submit a stored PIN the token refuses only once") {
		every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } coAnswers {
			delay(100)
			refusedListing()
		}

		coroutineScope {
			List(3) { async { repository.listAvailableCertificates(promptForLocked = false) } }.awaitAll()
		}

		coVerify(exactly = 1) { tokenService.loadCertificatesSilent(card, "0000".sensitive()) }
	}

	test("signing asks for the PIN instead of submitting a stored PIN the slot refused while listing") {
		every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } returns refusedListing()
		coEvery { tokenService.requestPin(card) } returns null

		repository.listAvailableCertificates(promptForLocked = false)
		repository.signDocument(signingParameters(slotId = 0L))
			.shouldBeLeft() shouldBe SigningError.pinEntryCancelled(card.name)

		coVerify(exactly = 0) { tokenService.openSigningToken(any(), "0000".sensitive()) }
		coVerify(exactly = 1) { tokenService.requestPin(card) }
	}

	test("a stored PIN the token refused while signing is not submitted to it again") {
		val refusingConnection = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws wrongPin()
		}
		every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
		coEvery { tokenService.openSigningToken(card, "0000".sensitive()) } returns signingToken(refusingConnection)
		coEvery { tokenService.requestPin(card) } returns null

		repeat(2) { repository.signDocument(signingParameters(slotId = 0L)).shouldBeLeft() }

		coVerify(exactly = 1) { tokenService.openSigningToken(card, "0000".sensitive()) }
		verify(exactly = 1) { refusingConnection.close() }
		coVerify(exactly = 2) { tokenService.requestPin(card) }
	}

	/**
	 * Sign with the certificate on [slotId] of the card, and check that the signature ends cancelled, with no
	 * result. [arrange] gets the function that cancels it, for a mock to call.
	 */
	suspend fun CoroutineScope.signCancelled(slotId: Long?, arrange: (cancel: () -> Unit) -> Unit) {
		lateinit var signing: Job
		var outcome: OperationResult<SigningResult>? = null
		arrange { signing.cancel() }

		signing = launch(start = CoroutineStart.LAZY) {
			outcome = repository.signDocument(signingParameters(slotId))
		}
		signing.join()

		signing.isCancelled shouldBe true
		outcome.shouldBeNull()
	}

	listOf(
		"refuses its stored PIN" to wrongPin(),
		"gives up the login with its stored PIN" to
			DSSException("Login failed", IOException("load failed", LoginException().apply {
				initCause(Exception("CKR_FUNCTION_CANCELED"))
			})),
	).forEach { (happening, failure) ->
		test("a signature cancelled while the token $happening ends cancelled and asks for no PIN") {
			val connection = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
			coEvery { tokenService.openSigningToken(card, "0000".sensitive()) } returns signingToken(connection)
			coEvery { tokenService.requestPin(card) } returns null

			signCancelled(slotId = 0L) { cancel ->
				every { connection.keys } answers {
					cancel()
					throw failure
				}
			}

			coVerify(exactly = 0) { tokenService.requestPin(any()) }
			verify(exactly = 1) { connection.close() }
		}
	}

	test("a signature cancelled before it logs in with the stored PIN does not open the token") {
		val connection = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		every { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(any(), any()) } returns signingToken(connection)

		signCancelled(slotId = 0L) { cancel ->
			coEvery { tokenService.probeTokenPresent(card) } coAnswers {
				cancel()
				true
			}
		}

		coVerify(exactly = 0) { tokenService.openSigningToken(any(), any()) }
	}

	test("a signature cancelled while it looks up the slot of its certificate does not log in there") {
		val connection = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		every { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(any(), any()) } returns signingToken(connection)

		signCancelled(slotId = null) { cancel ->
			coEvery { tokenService.listCertificatesNoLogin(card) } coAnswers {
				cancel()
				listOf(certificate.copy(pkcs11SlotId = 1L)).right()
			}
		}

		coVerify(exactly = 1) { tokenService.openSigningToken(any(), any()) }
		coVerify(exactly = 1) { tokenService.openSigningToken(card, "1234".sensitive()) }
	}

	listOf(
		"closed without a PIN" to null,
		"answered with a PIN" to "1234".sensitive(),
	).forEach { (answer, pin) ->
		test("a signature cancelled while its PIN dialog is open, then $answer, ends cancelled with no login") {
			val connection = mockk<AbstractSignatureTokenConnection>(relaxed = true)
			every { connection.keys } returns emptyList()
			every { credentialStore.getPassword(any(), card.id) } returns null
			coEvery { tokenService.openSigningToken(any(), any()) } returns signingToken(connection)

			signCancelled(slotId = 0L) { cancel ->
				coEvery { tokenService.requestPin(card) } coAnswers {
					cancel()
					pin
				}
			}

			coVerify(exactly = 0) { tokenService.openSigningToken(any(), any()) }
		}
	}

	test("a signature cancelled while a token without its certificate is read ends cancelled") {
		val connection = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		every { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(card, "1234".sensitive()) } returns signingToken(connection)

		signCancelled(slotId = 0L) { cancel ->
			every { connection.keys } answers {
				cancel()
				emptyList()
			}
		}

		verify(exactly = 1) { connection.close() }
	}

	test("a listing cancelled while it looks whether the token is present does not submit the stored PIN") {
		lateinit var listing: Job
		var outcome: OperationResult<CertificateDiscoveryResult>? = null
		every { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		coEvery { tokenService.loadCertificatesSilent(any(), any()) } returns listOf(certificate).right()
		coEvery { tokenService.probeTokenPresent(card) } coAnswers {
			listing.cancel()
			true
		}

		listing = launch(start = CoroutineStart.LAZY) {
			outcome = repository.listAvailableCertificates(promptForLocked = false)
		}
		listing.join()

		listing.isCancelled shouldBe true
		outcome.shouldBeNull()
		coVerify(exactly = 0) { tokenService.loadCertificatesSilent(any(), any()) }
	}

	test("a JVM error the token closes with after it refused its stored PIN is logged") {
		val error = NoClassDefFoundError("sun/security/pkcs11/SunPKCS11")
		val refusal = wrongPin().apply { addSuppressed(error) }
		val refusingConnection = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } answers { throw wrongPin() }
			every { close() } throws error
		}
		every { credentialStore.getPassword(any(), card.id) } returnsMany
			listOf("0000".sensitive(), "1111".sensitive())
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } returns
			SigningError.loadCertificatesFromTokenFailed(card.name, cause = refusal).left()
		coEvery { tokenService.openSigningToken(card, "1111".sensitive()) } returns signingToken(refusingConnection)
		coEvery { tokenService.requestPin(card) } returns null

		val listing = loggedExceptionsOf { repository.listAvailableCertificates(promptForLocked = false).shouldBeRight() }
		val signing = loggedExceptionsOf { repository.signDocument(signingParameters(slotId = 0L)).shouldBeLeft() }

		listing shouldBe listOf(NoClassDefFoundError::class.java.name)
		signing shouldBe listOf(NoClassDefFoundError::class.java.name)
	}

	listOf(
		"an exception" to ProviderException("Token has been removed"),
		"a JVM error" to NoClassDefFoundError("sun/security/pkcs11/SunPKCS11"),
	).forEach { (kind, closeFailure) ->
		test("a stored PIN the token refused is not submitted again when the token then fails to close with $kind") {
			val refusingConnection = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
				every { keys } answers { throw wrongPin() }
				every { close() } throws closeFailure
			}
			every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
			coEvery { tokenService.openSigningToken(card, "0000".sensitive()) } returns signingToken(refusingConnection)
			coEvery { tokenService.requestPin(card) } returns null

			repeat(3) {
				repository.signDocument(signingParameters(slotId = 0L))
					.shouldBeLeft() shouldBe SigningError.pinEntryCancelled(card.name)
			}

			coVerify(exactly = 1) { tokenService.openSigningToken(card, "0000".sensitive()) }
			verify(exactly = 1) { refusingConnection.close() }
			coVerify(exactly = 3) { tokenService.requestPin(card) }
		}
	}

	test("a signature whose entered PIN is refused fails with the refusal, a failed close added to it") {
		val refusal = wrongPin()
		val closeFailure = ProviderException("Token has been removed")
		val refusingConnection = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws refusal
			every { close() } throws closeFailure
		}
		every { credentialStore.getPassword(any(), card.id) } returns null
		coEvery { tokenService.requestPin(card) } returns "0000".sensitive()
		coEvery { tokenService.openSigningToken(card, "0000".sensitive()) } returns signingToken(refusingConnection)

		repository.signDocument(signingParameters(slotId = 0L)).shouldBeLeft().cause shouldBe refusal

		refusal.suppressedExceptions shouldBe listOf(closeFailure)
	}

	test("a stored PIN a slot without the certificate accepts ends with no certificate found and no PIN prompt") {
		val emptySlot = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		every { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(card, "1234".sensitive()) } returns signingToken(emptySlot)

		repository.signDocument(signingParameters(slotId = 0L))
			.shouldBeLeft() shouldBe SigningError.noCertificateFoundForAlias(certificate.alias)

		coVerify(exactly = 0) { tokenService.requestPin(any()) }
		verify(exactly = 1) { emptySlot.close() }
	}

	test("a PIN entered for a slot where the certificate is not ends with no certificate found") {
		val emptySlot = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		every { credentialStore.getPassword(any(), card.id) } returns null
		coEvery { tokenService.requestPin(card) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(card, "1234".sensitive()) } returns signingToken(emptySlot)

		repository.signDocument(signingParameters(slotId = 0L))
			.shouldBeLeft() shouldBe SigningError.noCertificateFoundForAlias(certificate.alias)

		coVerify(exactly = 1) { tokenService.requestPin(card) }
		verify(exactly = 1) { emptySlot.close() }
	}

	test("a slot that refused the stored PIN does not keep it from another slot of the card") {
		val slotB = card.copy(pkcs11SlotId = 12L)
		val slotBConnection = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns emptyList()
		}
		every { credentialStore.getPassword(any(), card.id) } returns "0000".sensitive()
		coEvery { tokenService.loadCertificatesSilent(card, "0000".sensitive()) } returns refusedListing()
		coEvery { tokenService.openSigningToken(slotB, "0000".sensitive()) } returns signingToken(slotBConnection)
		coEvery { tokenService.requestPin(card) } returns null

		repository.listAvailableCertificates(promptForLocked = false)
		repository.signDocument(signingParameters(slotId = 12L))

		coVerify(exactly = 1) { tokenService.openSigningToken(slotB, "0000".sensitive()) }
	}
})
