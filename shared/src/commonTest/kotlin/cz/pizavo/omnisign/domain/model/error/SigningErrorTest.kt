package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

/**
 * Verifies the [SigningError] factories the web client turns a server's refusal into: each carries
 * its own keyed message, whose English names nothing the server alone knows, such as its timestamp
 * server, the algorithm or the certificate, and keeps the failed request as its cause.
 */
class SigningErrorTest : FunSpec({

	test("a timestamp the server could not obtain reads as such, without naming its timestamp server") {
		val cause = IllegalStateException("502 Bad Gateway")

		val error = SigningError.remoteTimestampFailed(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TIMESTAMP_FAILED)
		error.message shouldBe "The server could not obtain a timestamp. Try again later, or ask the " +
			"server's administrator to check the timestamp server it uses"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}

	test("an expired hash algorithm the server refused asks for another one") {
		val cause = IllegalStateException("422 Unprocessable Entity")

		val error = SigningError.remoteAlgorithmExpired(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_ALGORITHM_EXPIRED)
		error.message shouldBe "The server refuses to sign with this hash algorithm, as it has expired per " +
			"ETSI TS 119 312. Choose another hash algorithm"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}

	test("an expired signing key names its type, its size and its date") {
		val error = SigningError.expiredKey("RSA", 2048, "2027-01-01", details = "Sign with another certificate")

		error.text shouldBe LocalizableText.of(MessageKey.SIGNING_KEY_EXPIRED, "RSA", "2048", "2027-01-01")
		error.message shouldBe "The signing key, RSA with 2048 bits, expired on 2027-01-01 per ETSI TS 119 312. " +
			"Signatures created with a key of this type and size may fail validation."
		error.details shouldBe "Sign with another certificate"
	}

	test("an expired signing key the server refused asks for another certificate") {
		val cause = IllegalStateException("422 Unprocessable Entity")

		val error = SigningError.remoteKeyExpired(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_KEY_EXPIRED)
		error.message shouldBe "The server refuses to sign with this certificate, as the type and size of its key " +
			"have expired per ETSI TS 119 312. Choose another certificate"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}

	test("a revoked certificate the server refused asks for another one, without naming it") {
		val cause = IllegalStateException("422 Unprocessable Entity")

		val error = SigningError.remoteCertificateRevoked(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_CERTIFICATE_REVOKED)
		error.message shouldBe "The server did not sign the document: the signing certificate, or a certificate " +
			"above it in its chain, has been revoked or suspended. Choose another certificate, or ask the " +
			"server's administrator to replace it"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}

	test("certificates the server cannot access send the user to its administrator, without saying why") {
		val cause = IllegalStateException("503 Service Unavailable")

		val error = SigningError.remoteTokenAccessFailed(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TOKEN_ACCESS_FAILED)
		error.message shouldBe "The server cannot access its signing certificates or their keys. Try again later, " +
			"or ask the server's administrator to check them"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}

	test("a certificate and algorithms the server cannot sign with ask for others, without naming them") {
		val cause = IllegalStateException("400 Bad Request")

		val error = SigningError.remoteParametersInvalid(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_INVALID_PARAMETERS)
		error.message shouldBe "The server cannot sign with this combination of certificate and algorithms. Choose " +
			"another certificate or hash algorithm, or ask the server's administrator to check its signing settings"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}
})
