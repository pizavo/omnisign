package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

/**
 * Verifies the [ArchivingError] factories for a timestamp that failed: each carries its own keyed
 * message, and says what the failure tells of the timestamp server.
 */
class ArchivingErrorTest : FunSpec({

	test("a timestamp the server could not obtain for an extension reads as such, without naming its server") {
		val cause = IllegalStateException("502 Bad Gateway")

		val error = ArchivingError.remoteTimestampFailed(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TIMESTAMP_FAILED)
		error.message shouldBe "The server could not obtain a timestamp. Try again later, or ask the " +
			"server's administrator to check the timestamp server it uses"
		error.details shouldBe null
		error.kind shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}

	test("a timestamp that does not verify is the fault of its server, which the message names") {
		val error = ArchivingError.timestampNotVerified("http://tsa.example")

		error.text shouldBe LocalizableText.of(MessageKey.TIMESTAMP_NOT_VERIFIED, "http://tsa.example")
		error.message shouldBe "Timestamp server (http://tsa.example) returned a timestamp that does not " +
			"verify, so the document was left as it was. The server is probably set up wrongly. Tell its " +
			"operator, or use another timestamp server."
		error.kind shouldBe TimestampFailureKind.MALFORMED_RESPONSE
	}
})
