package cz.pizavo.omnisign

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import cz.pizavo.omnisign.ui.model.UiPreferences
import cz.pizavo.omnisign.ui.platform.loadUiPreferences
import cz.pizavo.omnisign.ui.platform.saveFormatPreference
import cz.pizavo.omnisign.ui.platform.saveLanguagePreference
import cz.pizavo.omnisign.ui.platform.saveThemePreference
import io.kotest.core.spec.style.FunSpec
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_save
import omnisign.composeapp.generated.resources.islandlayout_choice_not_saved
import omnisign.composeapp.generated.resources.settings_region_format_label
import omnisign.composeapp.generated.resources.settings_region_system_default
import omnisign.composeapp.generated.resources.settingscat_language_region
import omnisign.composeapp.generated.resources.toolbar_settings_description
import omnisign.composeapp.generated.resources.toolbar_switch_to_dark_theme
import omnisign.composeapp.generated.resources.toolbar_switch_to_light_theme
import org.jetbrains.compose.resources.getString

/**
 * UI tests for what [App] tells the user of a theme, a language or a date format it could not save: that the choice
 * holds until the app closes, which it does.
 *
 * The preference store is stubbed in every test, so nothing reads or writes the real preferences, and Koin does not
 * run, so there is neither a configuration nor a trust store.
 */
@OptIn(ExperimentalTestApi::class)
class AppUnsavedChoiceTest : FunSpec({

	beforeTest {
		mockkStatic(::loadUiPreferences, ::saveThemePreference, ::saveLanguagePreference, ::saveFormatPreference)
		every { loadUiPreferences() } returns
			UiPreferences(isDark = false, languageTag = "en", format = FormatPreferences(DateFormat.SYSTEM))
		every { saveThemePreference(any()) } returns true
		every { saveLanguagePreference(any()) } returns true
		every { saveFormatPreference(any()) } returns true
	}

	afterTest {
		unmockkStatic(::loadUiPreferences, ::saveThemePreference, ::saveLanguagePreference, ::saveFormatPreference)
	}

	/** Shows the app, whose links open nothing. */
	fun ComposeUiTest.showApp() = setContent {
		CompositionLocalProvider(LocalUriHandler provides mockk(relaxed = true)) { App() }
	}

	/** Waits until a node with [text] is shown. */
	fun ComposeUiTest.awaitText(text: String) =
		waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

	/** Chooses another date format in the settings and saves it. */
	suspend fun ComposeUiTest.saveOtherDateFormat() {
		onNodeWithContentDescription(getString(Res.string.toolbar_settings_description)).performClick()
		awaitText(getString(Res.string.settingscat_language_region))
		onAllNodesWithText(getString(Res.string.settingscat_language_region)).onFirst().performClick()
		awaitText(getString(Res.string.settings_region_format_label))
		onNodeWithText(getString(Res.string.settings_region_system_default)).performScrollTo().performClick()
		awaitText(DateFormat.DMY_DOT.displayPattern)
		onNodeWithText(DateFormat.DMY_DOT.displayPattern).performClick()
		onNodeWithText(getString(Res.string.action_save)).performClick()
	}

	test("a theme that cannot be saved is said to last until the app closes, and stays") {
		every { saveThemePreference(any()) } returns false
		val notSaved = getString(Res.string.islandlayout_choice_not_saved)
		val toLight = getString(Res.string.toolbar_switch_to_light_theme)
		val toDark = getString(Res.string.toolbar_switch_to_dark_theme)
		runComposeUiTest {
			showApp()
			onNodeWithContentDescription(toDark).performClick()

			awaitText(notSaved)
			onNodeWithContentDescription(toLight).assertExists()
			verify(exactly = 1) { saveThemePreference(true) }
		}
	}

	test("a choice that is saved is not remarked on") {
		val notSaved = getString(Res.string.islandlayout_choice_not_saved)
		val toLight = getString(Res.string.toolbar_switch_to_light_theme)
		val toDark = getString(Res.string.toolbar_switch_to_dark_theme)
		runComposeUiTest {
			showApp()
			onNodeWithContentDescription(toDark).performClick()
			waitUntil(timeoutMillis = 10_000) {
				onAllNodesWithContentDescription(toLight).fetchSemanticsNodes().isNotEmpty()
			}
			saveOtherDateFormat()
			mainClock.advanceTimeBy(1_000)

			onAllNodesWithText(notSaved).assertCountEquals(0)
			verify(exactly = 1) { saveFormatPreference(DateFormat.DMY_DOT) }
		}
	}

	listOf("language" to (false to true), "date format" to (true to false)).forEach { (which, saved) ->
		test("a $which that Save cannot keep is said to last until the app closes, and the other one is saved") {
			every { saveLanguagePreference(any()) } returns saved.first
			every { saveFormatPreference(any()) } returns saved.second
			val notSaved = getString(Res.string.islandlayout_choice_not_saved)
			val formatLabel = getString(Res.string.settings_region_format_label)
			runComposeUiTest {
				showApp()
				saveOtherDateFormat()

				awaitText(notSaved)
				onAllNodesWithText(formatLabel).assertCountEquals(0)
				verify(exactly = 1) { saveLanguagePreference("en") }
				verify(exactly = 1) { saveFormatPreference(DateFormat.DMY_DOT) }
			}
		}
	}
})
