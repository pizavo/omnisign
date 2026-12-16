package cz.pizavo.omnisign.commands.config

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.data.preferences.saveFormatPreferences
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify

/**
 * Behavioural tests for how `config date-format` reports saving a format.
 *
 * The store it saves through is stubbed in every test, so that no test writes the real
 * `preferences/format.json`. A format that cannot be saved ends the command with status 1 and an error
 * that says the format was not changed, without the success line, so that a script can tell from the
 * exit status alone that the old format is still in use.
 */
class ConfigDateFormatTest : FunSpec({

	beforeTest {
		mockkStatic(::saveFormatPreferences, ::loadFormatPreferences)
		every { loadFormatPreferences() } returns FormatPreferences()
	}

	afterTest { unmockkStatic(::saveFormatPreferences, ::loadFormatPreferences) }

	test("saves the format it is given and says so") {
		every { saveFormatPreferences(any()) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "date-format", "DMY_DOT"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "Date format set to DMY_DOT (dd.mm.yyyy)."
		verify(exactly = 1) { saveFormatPreferences(FormatPreferences(DateFormat.DMY_DOT)) }
	}

	test("reports a format it could not save and exits with status 1, without claiming success") {
		every { saveFormatPreferences(any()) } returns ConfigurationError.SaveFailed(
			text = LocalizableText.Literal("Could not save the format preferences to /config/preferences/format.json"),
			details = "AccessDeniedException",
		).left()

		val result = Omnisign().test(listOf("config", "date-format", "DMY_DOT"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ The date format was not changed: " +
			"Could not save the format preferences to /config/preferences/format.json"
		result.stderr shouldContain "Details: AccessDeniedException"
		result.stdout shouldNotContain "Date format set"
	}
})
