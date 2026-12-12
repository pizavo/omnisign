package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.Locale

/**
 * Verifies that a sanitized warning whose sentence names a count, such as "1 certificate", reads in Czech and Slovak
 * with the count in the plural form of the user's language wherever [localized] resolves it, as the timestamp
 * dialog's revocation screens do, rather than with the English phrase the sanitizer writes for the CLI and the
 * server spliced into the translated sentence.
 */
@OptIn(ExperimentalTestApi::class)
class WarningCountTextTest : FunSpec({

	/**
	 * Resolve texts with [resolve] in a composition under the language [tag], and restore the JVM's default locale,
	 * which the desktop's [LocalAppLocale] sets, afterwards.
	 */
	fun resolveWith(tag: String, resolve: @Composable () -> List<String>): List<String> {
		val locale = Locale.getDefault()
		var resolved = emptyList<String>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						resolved = resolve()
					}
				}
				waitUntil { resolved.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return resolved
	}

	/**
	 * Resolve each of [texts] with [localized] as the app does under the language [tag].
	 */
	fun resolveAll(tag: String, vararg texts: LocalizableText): List<String> =
		resolveWith(tag) { texts.map { it.localized() } }

	test("a list of texts resolves each in order, with a count in its Czech plural form") {
		val czech = resolveWith("cs") {
			listOf(
				LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "2 certificates"),
				LocalizableText.Literal("Plain text"),
			).localizedMessages()
		}

		czech shouldHaveSize 2
		czech[0] shouldContain "získat pro 2 certifikáty."
		czech[1] shouldBe "Plain text"
	}

	test("a count of certificates or timestamps takes its Czech plural form") {
		val czech = resolveAll(
			"cs",
			LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate"),
			LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "3 certificates"),
			LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "5 certificates"),
			LocalizableText.of(MessageKey.WARNING_TIMESTAMP_BROKEN, "2 timestamps"),
		)

		czech[0] shouldContain "získat pro 1 certifikát."
		czech[1] shouldContain "získat pro 3 certifikáty."
		czech[2] shouldContain "získat pro 5 certifikátů."
		czech[3] shouldContain "selhalo pro 2 časová razítka v tomto dokumentu"
		czech.forEach { it shouldNotContain "certificate" }
	}

	test("a count takes its Slovak plural form") {
		val slovak = resolveAll(
			"sk",
			LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate"),
			LocalizableText.of(MessageKey.WARNING_TIMESTAMP_BROKEN, "5 timestamps"),
		)

		slovak[0] shouldContain "získať pre 1 certifikát."
		slovak[1] shouldContain "zlyhalo pre 5 časových pečiatok v tomto dokumente"
	}

	test("an argument after the count keeps its place") {
		val czech = resolveAll(
			"cs",
			LocalizableText.of(
				MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME,
				"2 certificates",
				"2026-12-31 10:00 UTC",
			),
		)

		czech[0] shouldContain "Data o zneplatnění pro 2 certifikáty jsou starší"
		czech[0] shouldContain "do 2026-12-31 10:00 UTC;"
	}

	test("English keeps the count phrase as the sanitizer wrote it") {
		val english = resolveAll("en", LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "2 certificates"))

		english[0] shouldContain "could not be retrieved for 2 certificates."
	}
})
