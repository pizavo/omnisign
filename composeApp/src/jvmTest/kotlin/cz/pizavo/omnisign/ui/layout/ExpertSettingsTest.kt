package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.LocalReadOnly
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import java.util.Locale

/**
 * UI tests for [ExpertSettings]: the settings it wraps show their values but are locked until the user has agreed to
 * the expert mode, one agreement unlocks every section, turning the mode off locks them again and keeps what was
 * changed, and its texts are shown in full in every language of the app.
 */
@OptIn(ExperimentalTestApi::class)
class ExpertSettingsTest : FunSpec({

	val locked = "These settings are locked, as a wrong value can do harm."
	val turnOn = "Turn on expert mode"
	val question = "Turn on expert mode?"
	val explained = "Expert mode unlocks settings that can do harm. With a wrong value, OmniSign may trust what it " +
		"should not, or no longer work as it should. Change them only if you know what they do.\n\n" +
		"Expert mode ends when you close Settings."
	val agree = "I understand, turn it on"
	val on = "Expert mode is on until you close Settings."
	val turnOff = "Turn off"

	/**
	 * Show a section for each of [names], each with a button that counts its clicks and is named after the section and
	 * the count, in the width the settings dialog has at least for a section, in the language [tag], and run [check]
	 * on them. The form around them is read-only when [readOnly], and the user agreed before it was drawn when
	 * [agreed]. The JVM's default locale, which the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun showSections(
		vararg names: String,
		tag: String = "en",
		readOnly: Boolean = false,
		agreed: Boolean = false,
		check: ComposeUiTest.() -> Unit,
	) {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag, LocalReadOnly provides readOnly) {
						LumoTheme {
							var expertMode by remember { mutableStateOf(agreed) }
							Column(Modifier.width(432.dp)) {
								names.forEach { name ->
									ExpertSettings(expertMode, { expertMode = it }) {
										var clicks by remember { mutableStateOf(0) }
										Button(text = "$name $clicks", onClick = { clicks++ })
										Text("Below $name")
									}
								}
							}
						}
					}
				}
				waitForIdle()
				check()
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("the settings show their values but are locked at first, and stay so when the user cancels") {
		showSections("Section") {
			onNodeWithText(locked).assertExists()
			onNodeWithText(on).assertDoesNotExist()
			onNodeWithText("Below Section").assertExists()
			onNodeWithText("Section 0").assertIsNotEnabled().performClick()
			onNodeWithText("Section 1").assertDoesNotExist()

			onNodeWithText(turnOn).performClick()
			onNodeWithText(question).assertExists()
			onNodeWithText(explained).assertExists()
			onNodeWithText("Section 0").assertIsNotEnabled()
			onNodeWithText("Cancel").performClick()

			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText(locked).assertExists()
			onNodeWithText("Section 0").assertIsNotEnabled()
		}
	}

	test("one agreement unlocks every section, and turning the mode off locks them again and keeps the changes") {
		showSections("First", "Second") {
			onAllNodesWithText(turnOn).onFirst().performClick()
			onNodeWithText(agree).performClick()

			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText(locked).assertDoesNotExist()
			onAllNodesWithText(on).assertCountEquals(2)
			onNodeWithText("First 0").assertIsEnabled().performClick()
			onNodeWithText("Second 0").assertIsEnabled()

			onAllNodesWithText(turnOff).onFirst().performClick()

			onNodeWithText(question).assertDoesNotExist()
			onAllNodesWithText(locked).assertCountEquals(2)
			onNodeWithText("First 1").assertIsNotEnabled()
			onNodeWithText("Second 0").assertIsNotEnabled()

			onAllNodesWithText(turnOn).onFirst().performClick()
			onNodeWithText(question).assertExists()
		}
	}

	test("a form that is read-only cannot be unlocked, and is locked although the user had agreed before") {
		showSections("Section", readOnly = true) {
			onNodeWithText(turnOn).assertIsNotEnabled()
			onNodeWithText("Section 0").assertIsNotEnabled()
		}
		showSections("Section", readOnly = true, agreed = true) {
			onNodeWithText(on).assertExists()
			onNodeWithText("Section 0").assertIsNotEnabled()
		}
	}

	for ((tag, texts) in mapOf(
		"en" to listOf(locked, turnOn, question, explained, "Cancel", agree, on, turnOff),
		"cs" to listOf(
			"Tato nastavení jsou zamčená, protože nesprávná hodnota může způsobit škodu.",
			"Zapnout expertní režim",
			"Zapnout expertní režim?",
			"Expertní režim odemkne nastavení, která mohou způsobit škodu. S nesprávnou hodnotou může OmniSign " +
				"důvěřovat něčemu, čemu by neměl, nebo přestat fungovat, jak má. Měňte je, jen pokud víte, co " +
				"dělají.\n\nExpertní režim skončí, jakmile zavřete Nastavení.",
			"Zrušit",
			"Rozumím, zapnout",
			"Expertní režim je zapnutý, dokud nezavřete Nastavení.",
			"Vypnout",
		),
		"sk" to listOf(
			"Tieto nastavenia sú zamknuté, pretože nesprávna hodnota môže spôsobiť škodu.",
			"Zapnúť expertný režim",
			"Zapnúť expertný režim?",
			"Expertný režim odomkne nastavenia, ktoré môžu spôsobiť škodu. S nesprávnou hodnotou môže OmniSign " +
				"dôverovať niečomu, čomu by nemal, alebo prestať fungovať, ako má. Meňte ich, len ak viete, čo " +
				"robia.\n\nExpertný režim sa skončí, len čo zatvoríte Nastavenia.",
			"Zrušiť",
			"Rozumiem, zapnúť",
			"Expertný režim je zapnutý, kým nezatvoríte Nastavenia.",
			"Vypnúť",
		),
	)) {
		test("every text and button is shown in full in the app's language: $tag") {
			val (lockedLine, unlock, title, text, cancel) = texts
			val (confirm, onLine, lock) = texts.takeLast(3)
			showSections("Section", tag = tag) {
				assertShownInFull(lockedLine)
				assertShownInFull(unlock, onOneLine = true)
				onNodeWithText(unlock).performClick()
				assertShownInFull(title)
				assertShownInFull(text)
				assertShownInFull(cancel, onOneLine = true)
				assertShownInFull(confirm, onOneLine = true)
				onNodeWithText(confirm).performClick()
				assertShownInFull(onLine)
				assertShownInFull(lock, onOneLine = true)
			}
		}
	}
})
