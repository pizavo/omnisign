package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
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
import javax.security.auth.login.LoginException

/**
 * Verifies how [DssTokenService] unlocks a PKCS#11 token whose library the user registered as having its own PIN pad:
 * a token with a pad asks for its PIN there and gets no PIN dialog, whether the login on the pad succeeds or fails,
 * while a token without one, such as a card in a reader without a pad, is sent nothing until the user has typed its
 * PIN into the dialog, as an empty PIN would count as a wrong one. The connection opened before the PIN was known is
 * closed again, and a dialog that gives no PIN, or a cancelled unlock, ends without a login.
 *
 * The tokens are [FakePkcs11Token]s, which record every login they are sent; the discovery and the probes are mocks,
 * so no PKCS#11 library is loaded and no process started.
 */
class DssTokenServicePinPadTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-PAD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/pinpad.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/** A PIN dialog that answers [pin] to every request. */
	fun dialog(pin: String?) = mockk<PasswordCallback> {
		every { requestPassword(any(), any()) } returns pin?.sensitive()
	}

	/**
	 * A token service that opens [token], whose library is registered as having its own PIN pad, asks for PINs
	 * through [dialog], and keeps unlocked sessions in [cache].
	 */
	fun service(token: FakePkcs11Token, dialog: PasswordCallback, cache: Pkcs11SessionCache = Pkcs11SessionCache()) =
		DssTokenService(
			dialog,
			pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
			probeCache = mockk(),
			candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
			prober = mockk(),
			configRepository = mockk<ConfigRepository> {
				coEvery { getCurrentConfig() } returns AppConfig(
					global = GlobalConfig(
						customPkcs11Libraries = listOf(
							CustomPkcs11Library("Pad", "/lib/pinpad.so", protectedAuthenticationPath = true),
						),
					),
				)
			},
			sessionCache = cache,
			openPkcs11Token = { _, callback -> token.connect(callback) },
		)

	test("a token with its own PIN pad is unlocked there, with no dialog") {
		val token = FakePkcs11Token(ownPinPad = true)
		val dialog = dialog("1234")
		val cache = Pkcs11SessionCache()

		val listed = service(token, dialog, cache).loadCertificates(card, null).shouldBeRight()

		listed.map { it.alias } shouldBe listOf(pkcs11CertAlias(token.certificate, card))
		token.logins shouldBe listOf(null)
		cache.get(card.id).shouldNotBeNull()
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("a login that fails on the token's own PIN pad ends the unlock, with no dialog after it") {
		val token = FakePkcs11Token(ownPinPad = true)
		token.atPinPad = { throw LoginException().apply { initCause(Exception("CKR_FUNCTION_CANCELED")) } }
		val dialog = dialog("1234")

		service(token, dialog).loadCertificates(card, null).shouldBeLeft()

		token.logins shouldBe listOf(null)
		token.openConnections.get() shouldBe 0
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("a token without a PIN pad gets no login before its PIN is typed, and is then unlocked with that PIN") {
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
		val cache = Pkcs11SessionCache()

		val listed = service(token, dialog, cache).loadCertificates(card, null).shouldBeRight()

		listed.map { it.alias } shouldBe listOf(pkcs11CertAlias(token.certificate, card))
		loginsAtDialog.shouldBeEmpty()
		connectionsAtDialog shouldBe listOf(0)
		token.logins shouldBe listOf("1234")
		token.openConnections.get() shouldBe 1
		cache.get(card.id).shouldNotBeNull()
		verify(exactly = 1) {
			dialog.requestPassword(
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT, "Card"),
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT_TITLE),
			)
		}
	}

	test("a token listed as needing no PIN is asked for it all the same once it turns out to have no PIN pad") {
		val token = FakePkcs11Token()
		val dialog = dialog("1234")

		service(token, dialog).loadCertificates(card.copy(requiresPin = false), null).shouldBeRight()

		token.logins shouldBe listOf("1234")
		verify(exactly = 1) { dialog.requestPassword(any(), any()) }
	}

	test("a token without a PIN pad that refuses the typed PIN is asked for it only once") {
		val token = FakePkcs11Token()
		val dialog = dialog("0000")

		service(token, dialog).loadCertificates(card, null).shouldBeLeft().details shouldBe "Bad password for PKCS11"

		token.logins shouldBe listOf("0000")
		token.openConnections.get() shouldBe 0
		verify(exactly = 1) { dialog.requestPassword(any(), any()) }
	}

	test("a token without a PIN pad whose dialog gives no PIN gets no login, and the error says the PIN is missing") {
		val token = FakePkcs11Token()

		val error = service(token, dialog(null)).loadCertificates(card, null).shouldBeLeft()

		error.message shouldBe SigningError.pinEntryCancelled(card.name).message
		error.details shouldBe MissingTokenPinException().message
		error.cause.shouldBeInstanceOf<MissingTokenPinException>()
		token.logins.shouldBeEmpty()
		token.openConnections.get() shouldBe 0
	}

	test("an unlock cancelled while the token is found to have no PIN pad ends cancelled, with no dialog") {
		lateinit var unlocking: Job
		var outcome: OperationResult<List<CertificateEntry>>? = null
		val token = FakePkcs11Token()
		token.atPinRequest = { unlocking.cancel() }
		val dialog = dialog("1234")
		val service = service(token, dialog)

		unlocking = launch(start = CoroutineStart.LAZY) { outcome = service.loadCertificates(card, null) }
		unlocking.join()

		unlocking.isCancelled shouldBe true
		outcome.shouldBeNull()
		token.logins.shouldBeEmpty()
		token.openConnections.get() shouldBe 0
		verify(exactly = 0) { dialog.requestPassword(any(), any()) }
	}

	test("a listing without prompting names a token without the control characters in its name") {
		val named = card.copy(name = "Card\u001B[2K")

		service(FakePkcs11Token(ownPinPad = true), dialog("1234")).loadCertificatesSilent(named, null).shouldBeLeft()
			.details shouldBe "PIN required for PKCS#11 token 'Card\\u001b[2K'"
	}

	listOf(null, "").forEach { pin ->
		test("a listing without prompting with ${pin?.let { "an empty PIN" } ?: "no PIN"} does not start the PIN pad") {
			val token = FakePkcs11Token(ownPinPad = true)

			service(token, dialog("1234")).loadCertificatesSilent(card, pin?.sensitive()).shouldBeLeft()
				.details shouldBe "PIN required for PKCS#11 token 'Card'"

			token.logins.shouldBeEmpty()
			token.openConnections.get() shouldBe 0
		}
	}

	listOf(null, "").forEach { pin ->
		test("a token opened to sign with ${pin?.let { "an empty PIN" } ?: "no PIN"} is sent no login") {
			val token = FakePkcs11Token()

			val opened = service(token, dialog("1234")).openSigningToken(card, pin?.sensitive()).shouldBeRight()
			val refusal = shouldThrow<Exception> { (opened.getDssToken() as AbstractSignatureTokenConnection).keys }

			refusal.missingTokenPin().shouldNotBeNull()
			token.logins.shouldBeEmpty()
		}
	}
})
