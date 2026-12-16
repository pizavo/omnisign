package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

/**
 * Verifies the [SigningError] factories the web client turns a server's refusal into: each carries
 * its own keyed message, whose English names neither the timestamp server nor the algorithm the
 * server alone knows, and keeps the failed request as its cause.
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
})
