package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Verifies that [DssTokenService.requestPin] asks for a token's PIN through the [PasswordCallback]'s dialog, and that
 * [DssTokenService.hasOwnPinPad] tells the PKCS#11 tokens whose library the user registered as having its own PIN pad
 * from the others, so that a caller lets such a token ask for its PIN there first. The library is recognised by the
 * file it names, so a token that discovery found under another spelling of its path, as through p11-kit's link to it,
 * is told as well, while a token whose library path is not known has no pad. [DssTokenService.requestPassword] hands
 * its caller's texts to the dialog as they are.
 *
 * The services that would enumerate or probe libraries are strict mocks, which no test reaches.
 */
class DssTokenServiceRequestPinTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-PAD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/pinpad.so", requiresPin = true, pkcs11SlotId = 1L,
	)
	val padLibrary = CustomPkcs11Library("Pad", "/lib/pinpad.so", protectedAuthenticationPath = true)

	/** A PIN dialog that answers [pin] to every request. */
	fun dialog(pin: String?) = mockk<PasswordCallback> {
		every { requestPassword(any(), any()) } returns pin?.sensitive()
	}

	/** A token service that asks for PINs through [callback] and whose configuration registers [libraries]. */
	fun service(callback: PasswordCallback, vararg libraries: CustomPkcs11Library): DssTokenService {
		val config = AppConfig(global = GlobalConfig(customPkcs11Libraries = libraries.toList()))
		val configRepository = mockk<ConfigRepository> { coEvery { getCurrentConfig() } returns config }
		return DssTokenService(
			callback,
			pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
			probeCache = mockk(),
			candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
			prober = mockk(),
			configRepository = configRepository,
		)
	}

	test("a token is asked for its PIN through the dialog") {
		val callback = dialog("1234")

		service(callback).requestPin(card) shouldBe "1234".sensitive()

		verify(exactly = 1) {
			callback.requestPassword(
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT, "Card"),
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT_TITLE),
			)
		}
	}

	test("a token whose library has its own PIN pad is asked through the dialog too, by a caller that needs its PIN") {
		val callback = dialog("1234")

		service(callback, padLibrary).requestPin(card) shouldBe "1234".sensitive()

		verify(exactly = 1) {
			callback.requestPassword(
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT, "Card"),
				LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT_TITLE),
			)
		}
	}

	test("a password a caller asks for with texts of its own is asked for through the dialog with those texts") {
		val callback = mockk<PasswordCallback> {
			every {
				requestPassword(
					LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT, "key.p12"),
					LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE),
				)
			} returns "secret".sensitive()
		}

		service(callback).requestPassword(
			LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT, "key.p12"),
			LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE),
		) shouldBe "secret".sensitive()
	}

	test("in English, the request reads as it always did, with the token's name as written") {
		val callback = dialog("1234")

		service(callback).requestPin(card.copy(name = "a%2\$s"))

		verify(exactly = 1) {
			callback.requestPassword(
				match { it.english() == "Enter PIN for a%2\$s" },
				match { it.english() == "PKCS#11 PIN Required" },
			)
		}
	}

	test("a cancelled dialog gives no PIN") {
		service(dialog(null)).requestPin(card).shouldBeNull()
	}

	test("a token whose library the user registered as having its own PIN pad has one") {
		service(mockk(), padLibrary).hasOwnPinPad(card) shouldBe true
	}

	test("a token found under another spelling of the path of a library with a PIN pad has one") {
		val folder = tempdir()
		val library = folder.resolve("opensc-pkcs11.so").apply { writeText("") }
		val registered = folder.resolve("pkcs11").apply { mkdirs() }.resolve("../opensc-pkcs11.so").path

		service(mockk(), padLibrary.copy(path = registered))
			.hasOwnPinPad(card.copy(path = library.absolutePath)) shouldBe true
	}

	test("a token whose library the user registered without a PIN pad has none") {
		service(mockk(), padLibrary.copy(protectedAuthenticationPath = false)).hasOwnPinPad(card) shouldBe false
	}

	test("a PIN pad registered for another library is not the token's") {
		service(mockk(), padLibrary.copy(path = "/lib/other.so")).hasOwnPinPad(card) shouldBe false
	}

	test("a token other than a PKCS#11 one has no PIN pad, even at the path of a library with one") {
		service(mockk(), padLibrary).hasOwnPinPad(card.copy(id = "file-PAD", type = TokenType.FILE)) shouldBe false
	}

	test("a PKCS#11 token with no library path has no PIN pad, even with one registered") {
		service(mockk(), padLibrary).hasOwnPinPad(card.copy(path = null)) shouldBe false
	}
})
