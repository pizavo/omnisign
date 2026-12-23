package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * Verifies that [profileFormTitle] says a profile is viewed where its form is read-only, as in the web app, and edited
 * where it is not, in English, Czech and Slovak.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileFormTitleTest : FunSpec({

	/**
	 * The title of a form that is [readOnly] under the language [tag], with the JVM's default locale, which the
	 * desktop's [LocalAppLocale] sets, restored afterwards.
	 */
	fun titleIn(tag: String, readOnly: Boolean): String {
		val locale = Locale.getDefault()
		var title = ""
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) { title = profileFormTitle(readOnly) }
				}
				waitUntil { title.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return title
	}

	test("a read-only form is titled as a view of the profile in each language") {
		listOf("en", "cs", "sk").map { titleIn(it, readOnly = true) } shouldBe
			listOf("View Profile", "Zobrazit profil", "Zobraziť profil")
	}

	test("a form that can be changed is titled as an edit of the profile in each language") {
		listOf("en", "cs", "sk").map { titleIn(it, readOnly = false) } shouldBe
			listOf("Edit Profile", "Upravit profil", "Upraviť profil")
	}
})
