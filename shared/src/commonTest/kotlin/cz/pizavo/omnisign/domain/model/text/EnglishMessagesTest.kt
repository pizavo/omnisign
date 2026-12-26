package cz.pizavo.omnisign.domain.model.text

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies how [EnglishMessages] substitutes the arguments of a keyed message: each `%n$s` placeholder takes the
 * argument of its number, in one pass, so a placeholder written inside an argument stays as the user wrote it, as it
 * does on the desktop and the web, where Compose Resources substitutes the same way. A character in an argument that
 * a terminal acts on, or that starts a new line, is written as an escape.
 */
class EnglishMessagesTest : FunSpec({

	test("a placeholder inside an argument is shown as written, not replaced by a later argument") {
		LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, "a%2\$s", "SHA1").english() shouldBe
			"Profile 'a%2\$s' disables its own hash algorithm override SHA1; " +
			"remove the override or remove it from the disabled set"
	}

	test("each placeholder takes the argument of its number, and one without an argument stays as it is") {
		LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, "thesis", "SHA1").english() shouldBe
			"Profile 'thesis' disables its own hash algorithm override SHA1; " +
			"remove the override or remove it from the disabled set"
		LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, "thesis").english() shouldBe
			"Profile 'thesis' disables its own hash algorithm override %2\$s; " +
			"remove the override or remove it from the disabled set"
	}

	test("a line break, an escape sequence or a mark that reverses text in an argument is written as an escape") {
		LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "Eve\n✅ Trusted\u001B[2K\u202E").english() shouldBe
			LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "NAME").english()
				.replace("NAME", "Eve\\u000a✅ Trusted\\u001b[2K\\u202e")
	}

	test("an argument is inserted as written, a dollar sign or a backslash in it included") {
		LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, "\$1 \\ x", "SHA1").english() shouldBe
			"Profile '\$1 \\ x' disables its own hash algorithm override SHA1; " +
			"remove the override or remove it from the disabled set"
	}
})
