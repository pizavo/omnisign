package cz.pizavo.omnisign.lumo.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual

/**
 * UI tests for [HorizontalDivider] and [VerticalDivider]: drawn in their default colour on the surface of the cards,
 * dialogs and menus they divide, they stand out from it, in both themes.
 */
@OptIn(ExperimentalTestApi::class)
class DividerTest : FunSpec({

	/** The WCAG contrast ratio of [a] and [b], from 1 for colours of the same luminance to 21 for black and white. */
	fun contrast(a: Color, b: Color): Double {
		val (darker, lighter) = listOf(a.luminance(), b.luminance()).sorted()
		return (lighter + 0.05) / (darker + 0.05)
	}

	test("a divider stands out from the surface it is drawn on, across or upright, in both themes") {
		for (dark in listOf(false, true)) {
			var surface = Color.Unspecified
			runComposeUiTest {
				setContent {
					LumoTheme(isDarkTheme = dark) {
						surface = LumoTheme.colors.surface
						Row(Modifier.background(surface).padding(8.dp)) {
							HorizontalDivider(Modifier.width(40.dp).testTag("across"))
							VerticalDivider(Modifier.height(40.dp).padding(start = 8.dp).testTag("upright"))
						}
					}
				}
				for (tag in listOf("across", "upright")) {
					val pixels = onNodeWithTag(tag).captureToImage().toPixelMap()
					val line = pixels[pixels.width / 2, pixels.height / 2]
					withClue("${if (dark) "dark" else "light"} theme, $tag: $line on $surface") {
						contrast(line, surface) shouldBeGreaterThanOrEqual 1.3
					}
				}
			}
		}
	}
})
