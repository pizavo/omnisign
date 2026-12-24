package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/**
 * Verifies [resolvePasswordOption] sentinel and passthrough behavior.
 */
class PasswordOptionResolverTest : FunSpec({

	val callback = mockk<PasswordCallback>()

	beforeTest { clearMocks(callback) }

	test("null raw value returns null without prompting") {
		resolvePasswordOption(null, callback).shouldBeNull()
		verify(exactly = 0) { callback.requestPassword(any(), any()) }
	}

	test("literal value is returned as-is without prompting") {
		resolvePasswordOption("s3cret".sensitive(), callback) shouldBe "s3cret".sensitive()
		verify(exactly = 0) { callback.requestPassword(any(), any()) }
	}

	test("an empty value and one with letters outside ASCII are passwords, returned as they are") {
		for (password in listOf("", " - ", "Řeřicha €")) {
			resolvePasswordOption(password.sensitive(), callback)?.value shouldBe password
		}
		verify(exactly = 0) { callback.requestPassword(any(), any()) }
	}

	test("sentinel '-' triggers interactive prompt and returns result") {
		every { callback.requestPassword(any(), any()) } returns "prompted-pw".sensitive()

		resolvePasswordOption("-".sensitive(), callback) shouldBe "prompted-pw".sensitive()
		verify(exactly = 1) {
			callback.requestPassword(
				LocalizableText.Literal("Timestamp server password"),
				LocalizableText.Literal("Timestamp Password"),
			)
		}
	}

	test("sentinel '-' returns null when user cancels prompt") {
		every { callback.requestPassword(any(), any()) } returns null

		resolvePasswordOption("-".sensitive(), callback).shouldBeNull()
	}

	test("custom prompt text is forwarded to callback") {
		every { callback.requestPassword(any(), any()) } returns "pw".sensitive()

		resolvePasswordOption("-".sensitive(), callback, prompt = "Custom prompt") shouldBe "pw".sensitive()
		verify {
			callback.requestPassword(
				LocalizableText.Literal("Custom prompt"),
				LocalizableText.Literal("Timestamp Password"),
			)
		}
	}

	test("PASSWORD_PROMPT_SENTINEL constant equals '-'") {
		PASSWORD_PROMPT_SENTINEL shouldBe "-"
	}
})

