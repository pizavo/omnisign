package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * Verifies that the error refusing a new profile the name of a stored one reads in the app's language, with the name
 * in its place, as the Profiles panel shows it.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileExistsTextTest : FunSpec({

	/**
	 * Resolve the error for a profile named [name] as the app does under the language [tag], and restore the JVM's
	 * default locale, which the desktop's [LocalAppLocale] sets, afterwards.
	 */
	fun resolve(tag: String, name: String): String {
		val error = ProfileError.Domain(ConfigurationError.profileExists(name).localizableText())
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

	test("the error names the profile in English, Czech and Slovak") {
		resolve("en", "thesis") shouldBe "Profile 'thesis' already exists; choose another name or edit that profile"
		resolve("cs", "thesis") shouldBe "Profil 'thesis' již existuje; zvolte jiný název nebo upravte tento profil"
		resolve("sk", "thesis") shouldBe "Profil 'thesis' už existuje; zvoľte iný názov alebo upravte tento profil"
	}
})
