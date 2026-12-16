package cz.pizavo.omnisign.lumo.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * UI tests for [Chip], [ElevatedChip] and [OutlinedChip]: each tells assistive technology, as a button, whether it is
 * selected, as the algorithm chips of the settings and profiles rely on to announce which algorithms are disabled.
 */
@OptIn(ExperimentalTestApi::class)
class ChipTest : FunSpec({

	/** A chip variant, by name, as a composable that draws it [selected] or not with [label], reporting clicks. */
	val variants: Map<String, @Composable (selected: Boolean, label: String, onClick: () -> Unit) -> Unit> = mapOf(
		"Chip" to { selected, label, onClick -> Chip(selected = selected, onClick = onClick) { Text(text = label) } },
		"ElevatedChip" to { selected, label, onClick ->
			ElevatedChip(selected = selected, onClick = onClick) { Text(text = label) }
		},
		"OutlinedChip" to { selected, label, onClick ->
			OutlinedChip(selected = selected, onClick = onClick) { Text(text = label) }
		},
	)

	test("a selected chip reports itself as a selected button, and one that is not as a button not selected") {
		variants.forEach { (name, chip) ->
			val clicks = mutableListOf<String>()
			runComposeUiTest {
				setContent {
					LumoTheme {
						Column {
							chip(true, "SHA-1") { clicks += "SHA-1" }
							chip(false, "SHA-256") { clicks += "SHA-256" }
						}
					}
				}
				withClue(name) {
					val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
					onNodeWithText("SHA-1").assertIsSelected().assert(button).performClick()
					onNodeWithText("SHA-256").assertIsNotSelected().assert(button).performClick()
				}
			}
			withClue(name) { clicks shouldBe listOf("SHA-1", "SHA-256") }
		}
	}
})
