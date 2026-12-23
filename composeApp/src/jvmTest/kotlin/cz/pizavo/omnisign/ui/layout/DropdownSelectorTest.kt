package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly

/**
 * UI tests for whether [DropdownSelector] opens when clicked: it goes by `enabled` as it is at the click, not as it
 * was when the selector first showed, so that a selector disabled until its options load opens once they have.
 */
@OptIn(ExperimentalTestApi::class)
class DropdownSelectorTest : FunSpec({

	/**
	 * Shows a selector of two options, with none selected, that is enabled as [initiallyEnabled] says, and runs
	 * [check], whose argument enables or disables it. Returns what was selected.
	 */
	fun show(initiallyEnabled: Boolean, check: ComposeUiTest.(setEnabled: (Boolean) -> Unit) -> Unit): List<String?> {
		var enabled by mutableStateOf(initiallyEnabled)
		val selected = mutableListOf<String?>()
		runComposeUiTest {
			setContent {
				DropdownSelector(
					selected = null,
					options = listOf("First option", "Second option"),
					onSelect = { selected += it },
					nullLabel = "Choose",
					showNullOption = false,
					enabled = enabled,
				)
			}
			check {
				enabled = it
				waitForIdle()
			}
		}
		return selected
	}

	test("a selector shown while disabled opens at the end of a click once it is enabled, and selects") {
		val selected = show(initiallyEnabled = false) { setEnabled ->
			setEnabled(true)
			onNodeWithText("Choose").performTouchInput { down(center) }
			onNodeWithText("First option").assertDoesNotExist()
			onNodeWithText("Choose").performTouchInput { up() }
			onNodeWithText("First option").assertIsDisplayed()
			onNodeWithText("Second option").performClick()
		}

		selected shouldContainExactly listOf("Second option")
	}

	test("a selector shown while enabled does not open once it is disabled") {
		val selected = show(initiallyEnabled = true) { setEnabled ->
			setEnabled(false)
			onNodeWithText("Choose").performClick()
			onNodeWithText("First option").assertDoesNotExist()
		}

		selected shouldContainExactly emptyList()
	}
})
