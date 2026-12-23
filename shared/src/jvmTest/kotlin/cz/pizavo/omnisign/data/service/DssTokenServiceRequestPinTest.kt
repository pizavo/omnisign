package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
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
 * Verifies how [DssTokenService.requestPin] asks for a token's PIN: through the [PasswordCallback]'s dialog, except for
 * a PKCS#11 token whose library the user registered as having its own PIN pad, which gets an empty PIN with no dialog,
 * as its login asks for the PIN on that pad. A signature that has to log in to a token again, as once the token has
 * been logged out for going unused, asks for its PIN this way. The library is recognised by the file it names, so a
 * token that discovery found under another spelling of its path, as through p11-kit's link to it, gets no dialog
 * either, while a token whose library path is not known gets the dialog.
 *
 * The services that would enumerate or probe libraries are strict mocks, which no test reaches.
 */
class DssTokenServiceRequestPinTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-PAD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/pinpad.so", requiresPin = true, pkcs11SlotId = 1L,
	)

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

	test("a token whose library has its own PIN pad gets an empty PIN, with no dialog") {
		val callback = dialog("1234")

		service(callback, CustomPkcs11Library("Pad", "/lib/pinpad.so", protectedAuthenticationPath = true))
			.requestPin(card) shouldBe "".sensitive()

		verify(exactly = 0) { callback.requestPassword(any(), any()) }
	}

	test("a token found under another spelling of the path of a library with a PIN pad gets no dialog") {
		val folder = tempdir()
		val library = folder.resolve("opensc-pkcs11.so").apply { writeText("") }
		val registered = folder.resolve("pkcs11").apply { mkdirs() }.resolve("../opensc-pkcs11.so").path
		val callback = dialog("1234")

		service(callback, CustomPkcs11Library("Pad", registered, protectedAuthenticationPath = true))
			.requestPin(card.copy(path = library.absolutePath)) shouldBe "".sensitive()

		verify(exactly = 0) { callback.requestPassword(any(), any()) }
	}

	test("a token whose library has no PIN pad of its own is asked for its PIN through the dialog") {
		val callback = dialog("1234")

		service(callback, CustomPkcs11Library("Card", "/lib/pinpad.so")).requestPin(card) shouldBe "1234".sensitive()

		verify(exactly = 1) { callback.requestPassword("Enter PIN for Card", "PKCS#11 PIN Required") }
	}

	test("a PIN pad registered for another library does not spare a token the dialog") {
		val callback = dialog("1234")

		service(callback, CustomPkcs11Library("Other", "/lib/other.so", protectedAuthenticationPath = true))
			.requestPin(card) shouldBe "1234".sensitive()

		verify(exactly = 1) { callback.requestPassword(any(), any()) }
	}

	test("a token other than a PKCS#11 one is asked through the dialog, even at the path of a library with a PIN pad") {
		val callback = dialog("1234")
		val keystore = card.copy(id = "file-PAD", type = TokenType.FILE)

		service(callback, CustomPkcs11Library("Pad", "/lib/pinpad.so", protectedAuthenticationPath = true))
			.requestPin(keystore) shouldBe "1234".sensitive()

		verify(exactly = 1) { callback.requestPassword(any(), any()) }
	}

	test("a PKCS#11 token with no library path is asked through the dialog, even with a PIN pad registered") {
		val callback = dialog("1234")

		service(callback, CustomPkcs11Library("Pad", "/lib/pinpad.so", protectedAuthenticationPath = true))
			.requestPin(card.copy(path = null)) shouldBe "1234".sensitive()

		verify(exactly = 1) { callback.requestPassword(any(), any()) }
	}

	test("a cancelled dialog gives no PIN") {
		service(dialog(null)).requestPin(card).shouldBeNull()
	}
})
