package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Text
import io.kotest.core.spec.style.FunSpec

/**
 * UI tests for how [IslandSidePanel] scrolls its body: a body with another content key opens at its top, however far
 * the one before it was scrolled, and a body with the same content key keeps its place.
 */
@OptIn(ExperimentalTestApi::class)
class IslandSidePanelTest : FunSpec({

	/**
	 * Shows a panel headed [title] in a scene lower than its body, which is named after [contentKey]: a text ending
	 * in `top`, a gap taller than the scene, and a text ending in `bottom`.
	 */
	fun ComposeUiTest.showPanel(title: () -> String, contentKey: () -> String) {
		setContent {
			LumoTheme(isDarkTheme = false) {
				Box(Modifier.size(300.dp, 400.dp)) {
					IslandSidePanel(
						visible = true,
						title = title(),
						contentKey = contentKey(),
						onClose = {},
						panelWidth = 300.dp,
					) {
						Text("${contentKey()} top")
						Spacer(Modifier.height(1_000.dp))
						Text("${contentKey()} bottom")
					}
				}
			}
		}
	}

	test("a body with another content key opens at its top after the one before it was scrolled down") {
		var contentKey by mutableStateOf("first")
		runComposeUiTest {
			showPanel(title = { "Panel" }, contentKey = { contentKey })
			onNodeWithText("first bottom").performScrollTo().assertIsDisplayed()
			onNodeWithText("first top").assertIsNotDisplayed()

			contentKey = "second"
			waitForIdle()

			onNodeWithText("second top").assertIsDisplayed()
			onNodeWithText("second bottom").assertIsNotDisplayed()
		}
	}

	test("a body with the same content key keeps its place when the panel's title changes") {
		var title by mutableStateOf("Before")
		runComposeUiTest {
			showPanel(title = { title }, contentKey = { "same" })
			onNodeWithText("same bottom").performScrollTo()

			title = "After"
			waitForIdle()

			onNodeWithText("After").assertIsDisplayed()
			onNodeWithText("same bottom").assertIsDisplayed()
			onNodeWithText("same top").assertIsNotDisplayed()
		}
	}
})
