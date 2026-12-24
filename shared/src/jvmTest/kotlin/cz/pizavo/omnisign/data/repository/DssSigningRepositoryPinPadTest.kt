package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.DssTokenService
import cz.pizavo.omnisign.data.service.FakePkcs11Token
import cz.pizavo.omnisign.data.service.MissingTokenPinException
import cz.pizavo.omnisign.data.service.Pkcs11CandidateCollector
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import javax.security.auth.login.LoginException

/**
 * Verifies how [DssSigningRepository] signs with a PKCS#11 token whose library the user registered as having its own
 * PIN pad: a token with a pad asks for its PIN there, and OmniSign shows no dialog of its own; a token without one,
 * such as a card in a reader without a pad, is sent nothing until the user has typed its PIN into OmniSign's dialog,
 * which opens once, and the connection opened before the PIN was known is closed again. A dialog that gives no PIN,
 * as on a server, where nobody can answer, ends the signature without a login and with an error that says that the
 * PIN is missing. A stored PIN is used first, as for any other token, and an empty stored one counts as none.
 *
 * The [DssTokenService] is a real one that opens a [FakePkcs11Token] and discovers no other token; the fake token
 * records every login it is sent, so no PKCS#11 library is loaded and no key of this machine used.
 */
class DssSigningRepositoryPinPadTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-PAD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/pinpad.so", requiresPin = true, pkcs11SlotId = 1L,
	)
	val config = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
			customPkcs11Libraries = listOf(
				CustomPkcs11Library("Pad", "/lib/pinpad.so", protectedAuthenticationPath = true),
			),
		),
	)
	val trustStore = FileTrustStore(tempdir().toPath())
	val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
	every { dssServiceFactory.buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
	every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(CommonCertificateVerifier())
	}

	/** A PIN dialog that answers [pin] to every request. */
	fun dialog(pin: String?) = mockk<PasswordCallback> {
		every { requestPassword(any(), any()) } returns pin?.sensitive()
	}

	/**
	 * A repository that signs with [token], the only one its discovery finds, whose stored PIN is [storedPin], and
	 * asks for a PIN through [dialog].
	 */
	fun repository(token: FakePkcs11Token, dialog: PasswordCallback, storedPin: String? = null): DssSigningRepository {
		val configRepository = mockk<ConfigRepository> { coEvery { getCurrentConfig() } returns config }
		val tokenLocks = Pkcs11TokenLocks()
		val sessionCache = Pkcs11SessionCache(tokenLocks = tokenLocks)
		val dssTokenService = DssTokenService(
			dialog,
			pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
			probeCache = mockk { every { probeLibrary(any()) } returns listOf(mockk()) },
			candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
			prober = mockk(relaxed = true),
			configRepository = configRepository,
			sessionCache = sessionCache,
			tokenLocks = tokenLocks,
			openPkcs11Token = { _, callback -> token.connect(callback) },
		)
		val tokenService = object : TokenService by dssTokenService {
			override suspend fun discoverTokens(): OperationResult<List<TokenInfo>> = listOf(card).right()
		}
		return DssSigningRepository(
			tokenService, configRepository,
			mockk<CredentialStore> { every { getPassword(any(), any()) } returns storedPin?.sensitive() },
			dssServiceFactory, AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			trustStore, DocumentInputErrorDetector(), sessionCache, SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), tokenLocks, signingKeyCheckerAt(),
		)
	}

	/** Sign a one-page PDF with the key of [token] through [repository]. */
	suspend fun sign(repository: DssSigningRepository, token: FakePkcs11Token): OperationResult<SigningResult> {
		val pdf = ByteArrayOutputStream()
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(pdf)
		}
		return repository.signDocument(
			SigningParameters(
				inputBytes = pdf.toByteArray(),
				inputName = "input.pdf",
				certificateAlias = pkcs11CertAlias(token.certificate, card),
				certificateSlotId = card.pkcs11SlotId,
				addTimestamp = false,
			),
		)
	}

	test("a token with its own PIN pad signs after a login there, with no dialog") {
		val token = FakePkcs11Token(ownPinPad = true)
		val dialog = dialog("1234")

		sign(repository(token, dialog), token).shouldBeRight()

		token.logins shouldBe listOf(null)
		token.openConnections.get() shouldBe 0
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("a login that fails on the token's own PIN pad ends the signature, with no dialog after it") {
		val token = FakePkcs11Token(ownPinPad = true)
		token.atPinPad = { throw LoginException().apply { initCause(Exception("CKR_FUNCTION_CANCELED")) } }
		val dialog = dialog("1234")

		sign(repository(token, dialog), token).shouldBeLeft()

		token.logins shouldBe listOf(null)
		token.openConnections.get() shouldBe 0
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("a token without a PIN pad gets no login before its PIN is typed, and then signs with that PIN") {
		val token = FakePkcs11Token()
		val loginsAtDialog = mutableListOf<String?>()
		val connectionsAtDialog = mutableListOf<Int>()
		val dialog = mockk<PasswordCallback> {
			every { requestPassword(any(), any()) } answers {
				loginsAtDialog += token.logins
				connectionsAtDialog += token.openConnections.get()
				"1234".sensitive()
			}
		}

		sign(repository(token, dialog), token).shouldBeRight()

		loginsAtDialog.shouldBeEmpty()
		connectionsAtDialog shouldBe listOf(0)
		token.logins shouldBe listOf("1234")
		token.openConnections.get() shouldBe 0
		verify(exactly = 1) {
			dialog.requestPassword(
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT, "Card"),
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT_TITLE),
			)
		}
	}

	test("a token without a PIN pad that refuses the typed PIN ends the signature after that one login") {
		val token = FakePkcs11Token()
		val dialog = dialog("0000")

		sign(repository(token, dialog), token).shouldBeLeft()

		token.logins shouldBe listOf("0000")
		token.openConnections.get() shouldBe 0
		verify(exactly = 1) { dialog.requestPassword(any(), any()) }
	}

	test("a dialog that gives no PIN, as a server's never does, ends the signature without a login") {
		val token = FakePkcs11Token()

		val error = sign(repository(token, dialog(null)), token).shouldBeLeft()

		error.message shouldBe SigningError.pinEntryCancelled(card.name).message
		error.details shouldBe MissingTokenPinException().message
		error.cause.shouldBeInstanceOf<MissingTokenPinException>()
		token.logins.shouldBeEmpty()
		token.openConnections.get() shouldBe 0
	}

	test("a signature cancelled while the token is found to have no PIN pad ends cancelled, with no dialog") {
		lateinit var signing: Job
		var outcome: OperationResult<SigningResult>? = null
		val token = FakePkcs11Token()
		token.atPinRequest = { signing.cancel() }
		val dialog = dialog("1234")
		val repository = repository(token, dialog)

		signing = launch(start = CoroutineStart.LAZY) { outcome = sign(repository, token) }
		signing.join()

		signing.isCancelled shouldBe true
		outcome.shouldBeNull()
		token.logins.shouldBeEmpty()
		token.openConnections.get() shouldBe 0
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("a stored PIN signs with a token without a PIN pad, with no dialog") {
		val token = FakePkcs11Token()
		val dialog = dialog(null)

		sign(repository(token, dialog, storedPin = "1234"), token).shouldBeRight()

		token.logins shouldBe listOf("1234")
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("an empty stored PIN is not sent to the token, whose PIN is asked for as though none were stored") {
		val token = FakePkcs11Token()
		val dialog = dialog("1234")
		val repository = repository(token, dialog, storedPin = "")

		repository.listAvailableCertificates(promptForLocked = false)
		token.logins.shouldBeEmpty()

		sign(repository, token).shouldBeRight()

		token.logins shouldBe listOf("1234")
		verify(exactly = 1) { dialog.requestPassword(any(), any()) }
	}
})
