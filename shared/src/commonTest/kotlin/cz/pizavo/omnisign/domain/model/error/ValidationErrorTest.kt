package cz.pizavo.omnisign.domain.model.error

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

/**
 * Verifies the [ValidationError] factory the web client turns a server's unusable validation policy
 * into: its keyed message names neither the policy file nor what is wrong with it, and the error
 * keeps the failed request as its cause.
 */
class ValidationErrorTest : FunSpec({

	test("a validation policy the server cannot use sends the user to its administrator") {
		val cause = IllegalStateException("500 Internal Server Error")

		val error = ValidationError.remotePolicyInvalid(cause = cause)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_INVALID_POLICY)
		error.message shouldBe "The server's validation policy cannot be used. Ask the server's " +
			"administrator to check it"
		error.details shouldBe null
		error.cause shouldBeSameInstanceAs cause
	}
})
