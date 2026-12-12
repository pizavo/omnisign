package cz.pizavo.omnisign.lumo

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * UI tests for [LumoContextMenuRepresentation]: an item that is not available, as Copy is with nothing selected,
 * looks and acts disabled, and a menu with nothing to offer closes, as in Compose's own menu.
 */
@OptIn(ExperimentalTestApi::class)
class LumoContextMenuRepresentationTest : FunSpec({

	test("an unavailable item is disabled, and a click on it runs nothing and leaves the menu open") {
		var copied = 0
		var pasted = 0
		val state = openMenu()
		runComposeUiTest {
			setContent {
				LumoTheme {
					LumoContextMenuRepresentation().Representation(state) {
						listOf(
							ContextMenuItem("Copy", enabled = false) { copied++ },
							ContextMenuItem("Paste") { pasted++ },
						)
					}
				}
			}

			onNodeWithText("Copy").assertIsNotEnabled().performClick()
			waitForIdle()
			state.status.shouldBeInstanceOf<ContextMenuState.Status.Open>()
			onNodeWithText("Paste").assertIsEnabled().performClick()
		}

		copied shouldBe 0
		pasted shouldBe 1
		state.status shouldBe ContextMenuState.Status.Closed
	}

	test("an unavailable item is drawn in the theme's disabled text colour, an available one in its text colour") {
		var disabledText = Color.Unspecified
		val state = openMenu()
		runComposeUiTest {
			setContent {
				LumoTheme(isDarkTheme = false) {
					disabledText = LumoTheme.colors.textDisabled
					LumoContextMenuRepresentation().Representation(state) {
						listOf(ContextMenuItem("Copy", enabled = false) {}, ContextMenuItem("Paste") {})
					}
				}
			}

			val grey = minOf(disabledText.red, disabledText.green, disabledText.blue) - 1f / 255
			darkestChannel(onNodeWithText("Copy").captureToImage()) shouldBeGreaterThanOrEqualTo grey
			darkestChannel(onNodeWithText("Paste").captureToImage()) shouldBeLessThan grey
		}
	}

	test("a menu with nothing to offer closes") {
		val state = openMenu()
		runComposeUiTest {
			setContent {
				LumoTheme {
					LumoContextMenuRepresentation().Representation(state) { emptyList() }
				}
			}
			waitForIdle()
		}

		state.status shouldBe ContextMenuState.Status.Closed
	}
})

/**
 * A context menu state that is open near the top left corner of the window, as a right click there leaves it.
 */
private fun openMenu(): ContextMenuState = ContextMenuState().apply {
	status = ContextMenuState.Status.Open(Rect(10f, 10f, 10f, 10f))
}

/**
 * The darkest colour channel among the pixels of [image], from 0 to 1. Text drawn on a lighter background leaves no
 * channel darker than its colour's own, as antialiasing only blends that colour with the background, so text drawn in
 * a light grey keeps every channel at the grey's level or above.
 */
private fun darkestChannel(image: ImageBitmap): Float {
	val pixels = image.toPixelMap()
	return (0 until pixels.width).minOf { x ->
		(0 until pixels.height).minOf { y -> pixels[x, y].let { minOf(it.red, it.green, it.blue) } }
	}
}
