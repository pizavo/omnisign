package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.PolicyDifference
import cz.pizavo.omnisign.ui.model.PolicyDifference.ExpiredAlgorithms
import cz.pizavo.omnisign.ui.model.PolicyDifference.OwnDate
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import java.util.Locale
import java.util.TimeZone

/**
 * UI tests for [PolicyDifferencesNotice]: the line it writes for each kind of [PolicyDifference], in English, Czech and
 * Slovak, with each date on its own day in the app's date format, and the button to follow the policy, in whose place
 * the notice says what the next save does once it was clicked. It shows nothing without a difference.
 */
@OptIn(ExperimentalTestApi::class)
class PolicyDifferencesNoticeTest : FunSpec({

	val ahead = LocalDate(2030, 12, 31)
	val passed = LocalDate(2026, 12, 1)
	val everyKind = listOf(
		OwnDate("RSA", 1900, ahead, passed = false),
		OwnDate("RIPEMD160", null, ahead, passed = false),
		OwnDate("ECDSA", null, ahead, passed = false),
		OwnDate("DSA", 1900, passed, passed = true),
		OwnDate("RSA", null, passed, passed = true),
	) + ExpiredAlgorithms.entries

	/**
	 * Show the notice about [differences] in the language [tag], with dates in [dateFormat], and run [check] on it. The
	 * JVM's default locale, which the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun showNotice(
		differences: List<PolicyDifference>,
		tag: String = "en",
		dateFormat: DateFormat = DateFormat.SYSTEM,
		followOnSave: Boolean = false,
		onFollow: () -> Unit = {},
		check: ComposeUiTest.() -> Unit,
	) {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(
						LocalAppLocale provides tag,
						LocalAppDateFormat provides dateFormat,
					) {
						LumoTheme { Column { PolicyDifferencesNotice(differences, followOnSave, onFollow) } }
					}
				}
				waitForIdle()
				check()
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	for ((tag, texts) in mapOf(
		"en" to listOf(
			"Your settings differ from the validation policy",
			"RSA, from 1900 bits: accepted until Tue, 31 December 2030",
			"RIPEMD160: accepted until Tue, 31 December 2030",
			"ECDSA: accepted until Tue, 31 December 2030 at the latest",
			"DSA, from 1900 bits: expired on Tue, 1 December 2026",
			"RSA: expired on Tue, 1 December 2026",
			"All expired algorithms are accepted, even MD5 and SHA-1",
			"Algorithms are rejected as soon as they expire",
			"Algorithms that had expired when the policy was issued are accepted, even MD5 and SHA-1",
			"Algorithms that had expired when the policy was issued are rejected",
			"Algorithms that have expired since the policy was issued are rejected",
			"There is a warning when an algorithm has expired since the policy was issued",
			"There is no warning when an algorithm has expired since the policy was issued",
			"Follow the validation policy",
		),
		"cs" to listOf(
			"Vaše nastavení se liší od zásad ověřování platnosti",
			"RSA, klíče od 1900 bitů: přijímá se do út 31. prosince 2030",
			"RIPEMD160: přijímá se do út 31. prosince 2030",
			"ECDSA: přijímá se nejdéle do út 31. prosince 2030",
			"DSA, klíče od 1900 bitů: platnost vypršela dne út 1. prosince 2026",
			"RSA: platnost vypršela dne út 1. prosince 2026",
			"Přijímají se všechny algoritmy, kterým vypršela platnost, i MD5 a SHA-1",
			"Algoritmy se odmítají, jakmile jim vyprší platnost",
			"Přijímají se algoritmy, kterým vypršela platnost ještě před vydáním zásad, i MD5 a SHA-1",
			"Algoritmy, kterým vypršela platnost ještě před vydáním zásad, se odmítají",
			"Algoritmy, kterým vypršela platnost až po vydání zásad, se odmítají",
			"Na algoritmus, kterému vypršela platnost až po vydání zásad, OmniSign upozorní",
			"Na algoritmus, kterému vypršela platnost až po vydání zásad, OmniSign neupozorní",
			"Řídit se zásadami ověřování platnosti",
		),
		"sk" to listOf(
			"Vaše nastavenia sa líšia od politiky validácie",
			"RSA, kľúče od 1900 bitov: prijíma sa do ut 31. decembra 2030",
			"RIPEMD160: prijíma sa do ut 31. decembra 2030",
			"ECDSA: prijíma sa najdlhšie do ut 31. decembra 2030",
			"DSA, kľúče od 1900 bitov: platnosť vypršala dňa ut 1. decembra 2026",
			"RSA: platnosť vypršala dňa ut 1. decembra 2026",
			"Prijímajú sa všetky algoritmy, ktorým vypršala platnosť, aj MD5 a SHA-1",
			"Algoritmy sa odmietajú, len čo im vyprší platnosť",
			"Prijímajú sa algoritmy, ktorým vypršala platnosť ešte pred vydaním politiky, aj MD5 a SHA-1",
			"Algoritmy, ktorým vypršala platnosť ešte pred vydaním politiky, sa odmietajú",
			"Algoritmy, ktorým vypršala platnosť až po vydaní politiky, sa odmietajú",
			"Na algoritmus, ktorému vypršala platnosť až po vydaní politiky, OmniSign upozorní",
			"Na algoritmus, ktorému vypršala platnosť až po vydaní politiky, OmniSign neupozorní",
			"Riadiť sa politikou validácie",
		),
	)) {
		test("names every difference in the app's language: $tag") {
			showNotice(everyKind, tag) { texts.forEach { onNodeWithText(it).assertExists() } }
		}
	}

	test("a date is in the app's date format and stays on its day west of Greenwich") {
		val timeZone = TimeZone.getDefault()
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
			showNotice(listOf(OwnDate("RSA", 1900, ahead, passed = false)), dateFormat = DateFormat.ISO_8601) {
				onNodeWithText("RSA, from 1900 bits: accepted until 2030-12-31").assertExists()
			}
		} finally {
			TimeZone.setDefault(timeZone)
		}
	}

	test("an algorithm's name is shown with its control characters escaped") {
		showNotice(listOf(OwnDate("RSA\u202E", null, ahead, passed = false)), dateFormat = DateFormat.ISO_8601) {
			onNodeWithText("RSA\\u202e: accepted until 2030-12-31").assertExists()
		}
	}

	test("shows nothing without a difference, also once the policy was chosen") {
		for (followOnSave in listOf(false, true)) {
			showNotice(emptyList(), followOnSave = followOnSave) {
				onRoot().fetchSemanticsNode().children.shouldBeEmpty()
			}
		}
	}

	for ((tag, texts) in mapOf(
		"en" to ("Follow the validation policy" to "OmniSign will follow the validation policy once you save."),
		"cs" to ("Řídit se zásadami ověřování platnosti" to
			"Po uložení se OmniSign bude řídit zásadami ověřování platnosti."),
		"sk" to ("Riadiť sa politikou validácie" to "Po uložení sa OmniSign bude riadiť politikou validácie."),
	)) {
		test("the button gives way to what the next save does once the policy was chosen: $tag") {
			val (button, onSave) = texts
			val differences = listOf(ExpiredAlgorithms.ALL_ACCEPTED)
			var follows = 0

			showNotice(differences, tag, onFollow = { follows++ }) {
				onNodeWithText(onSave).assertDoesNotExist()
				onNodeWithText(button).performClick()
				waitForIdle()
			}
			follows shouldBe 1
			showNotice(differences, tag, followOnSave = true) {
				onNodeWithText(onSave).assertExists()
				onNodeWithText(button).assertDoesNotExist()
			}
		}
	}
})
