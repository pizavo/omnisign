package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * Verifies the texts the renewal job offer shows for each [RenewalOfferError], a save that failed among them, which
 * is told in the app's language as the configuration's own error says it.
 */
@OptIn(ExperimentalTestApi::class)
class RenewalOfferErrorTextTest : FunSpec({

	/**
	 * Resolve [error] as the offer dialog does under the language [tag], and restore the JVM's default locale,
	 * which the desktop's [LocalAppLocale] sets, afterwards.
	 */
	fun resolve(tag: String, error: RenewalOfferError): String {
		val locale = Locale.getDefault()
		var resolved = ""
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						resolved = error.resolve()
					}
				}
				waitUntil { resolved.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return resolved
	}

	test("a save that failed is told as the configuration's error says it, in the app's language") {
		val readOnly = RenewalOfferError.SaveFailed(LocalizableText.of(MessageKey.CONFIG_READ_ONLY, "/cfg/config.json"))

		resolve("en", readOnly) shouldBe
			"The configuration file /cfg/config.json is read-only, so the change was not saved."
		resolve("cs", readOnly) shouldBe
			"Konfigurační soubor /cfg/config.json je pouze pro čtení, proto změna nebyla uložena."
	}

	test("a job that does not exist and a name a job has already are named") {
		resolve("en", RenewalOfferError.JobNotFound("nightly")) shouldBe "Job 'nightly' not found."
		resolve("en", RenewalOfferError.JobAlreadyExists("nightly")) shouldBe
			"A renewal job named 'nightly' already exists."
	}
})
