package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

/**
 * Verifies the [ArchivingError] factory the web client turns a server's timestamp failure into: it
 * carries its own keyed message, whose English names no timestamp server, since only the server
 * knows which one failed, and keeps the failed request as its cause.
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
})
