package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

/**
 * Verifies what [shownToClients] leaves of a token warning in and outside development mode, and what
 * [logLine] writes of it into the server's log.
 */
class TokenWarningDetailsTest : FunSpec({

	val raw = TokenDiscoveryWarning(
		tokenId = "pkcs11-0042",
		tokenName = "Seal",
		message = LocalizableText.Literal("/opt/vendor/libseal.so could not be loaded"),
		details = "CKR_DEVICE_ERROR",
	)
	val worded = LocalizableText.of(MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED, "Seal")
	val found = CertificateDiscoveryResult(
		certificates = listOf(
			AvailableCertificateInfo(
				alias = "seal",
				subjectDN = "CN=Seal",
				issuerDN = "CN=Test CA",
				validFrom = Instant.parse("2025-01-01T00:00:00Z"),
				validTo = Instant.parse("2030-01-01T00:00:00Z"),
				tokenType = "PKCS11",
				tokenName = "Card",
				keyUsages = listOf("nonRepudiation"),
			),
		),
		tokenWarnings = listOf(raw),
		lockedTokens = listOf(LockedTokenInfo("pkcs11-0043", "Locked", "PKCS11")),
	)

	test("outside development mode a client learns which token failed, in words of the project's own") {
		found.shownToClients(development = false) shouldBe
			found.copy(tokenWarnings = listOf(raw.copy(message = worded, details = null)))
	}

	test("a message with a key stays as it is and loses only its details") {
		val keyed = LocalizableText.of(MessageKey.SIGNING_PIN_ENTRY_CANCELLED, "Seal")

		found.copy(tokenWarnings = listOf(raw.copy(message = keyed), raw)).shownToClients(development = false)
			.tokenWarnings shouldContainExactly
			listOf(raw.copy(message = keyed, details = null), raw.copy(message = worded, details = null))
	}

	test("in development mode the answer stays as discovery gave it") {
		found.shownToClients(development = true) shouldBe found
	}

	test("the log names the token, the message and the details") {
		raw.logLine() shouldBe "The certificates of the token 'Seal' (pkcs11-0042) could not be listed: " +
			"/opt/vendor/libseal.so could not be loaded: CKR_DEVICE_ERROR"
	}

	test("the log line of a warning without details ends with its message") {
		raw.copy(message = worded, details = null).logLine() shouldBe
			"The certificates of the token 'Seal' (pkcs11-0042) could not be listed: " +
			"Failed to load certificates from token 'Seal'"
	}

	test("a control character from the token or its driver starts no line of the log") {
		TokenDiscoveryWarning(
			tokenId = "pkcs11-1\r2",
			tokenName = "Se\nal",
			message = LocalizableText.Literal("bad\nWARN forged"),
			details = "\u001B[2Kgone\u2028next",
		).logLine() shouldBe "The certificates of the token 'Se\\u000aal' (pkcs11-1\\u000d2) could not be " +
			"listed: bad\\u000aWARN forged: \\u001b[2Kgone\\u2028next"
	}
})
