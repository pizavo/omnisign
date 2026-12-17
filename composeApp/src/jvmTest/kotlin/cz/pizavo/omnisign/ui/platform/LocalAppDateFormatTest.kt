package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import java.util.Locale
import kotlin.time.Instant

/**
 * Verifies that [formattedDateTime] and [formattedDate] write a date in the format of [LocalAppDateFormat] and, under
 * the System default format, name its day and month in the UI language of [LocalAppLocale].
 */
@OptIn(ExperimentalTestApi::class)
class LocalAppDateFormatTest : FunSpec({

	val noon = Instant.parse("2026-03-14T12:00:00Z")

	/**
	 * Format [noon] as a date with a time and as a date alone, as the app does under the language [tag] and the date
	 * format [format], and restore the JVM's default locale, which the desktop's [LocalAppLocale] sets, afterwards.
	 */
	fun shown(tag: String, format: DateFormat): Pair<String, String> {
		val locale = Locale.getDefault()
		var shown = "" to ""
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag, LocalAppDateFormat provides format) {
						shown = noon.formattedDateTime() to noon.formattedDate()
					}
				}
				waitUntil { shown.first.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return shown
	}

	test("the System default format names the day and the month in the UI language") {
		val languages = listOf("cs", "sk", "en")
		val shownPerLanguage = languages.map { shown(it, DateFormat.SYSTEM) }

		shownPerLanguage shouldBe languages.map { tag ->
			noon.formatDateTime(dateFormat = DateFormat.SYSTEM, language = tag) to
				noon.formatDate(dateFormat = DateFormat.SYSTEM, language = tag)
		}
		shownPerLanguage.map { it.second } shouldBe
			listOf("so 14. března 2026", "so 14. marca 2026", "Sat, 14 March 2026")
		shownPerLanguage.first().first shouldStartWith "so 14. března 2026, "
	}

	test("a numeric format stays numeric in every UI language") {
		shown("cs", DateFormat.DMY_DOT).second shouldBe "14.03.2026"
		shown("sk", DateFormat.ISO_8601).first shouldStartWith "2026-03-14, "
	}
})
