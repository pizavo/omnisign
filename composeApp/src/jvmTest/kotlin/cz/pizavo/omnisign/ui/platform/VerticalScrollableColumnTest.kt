package cz.pizavo.omnisign.ui.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import io.kotest.matchers.shouldNotBe

/**
 * UI tests for [VerticalScrollableColumn]: content taller than the column gets a scrollbar thumb at the column's right
 * edge, in both themes. The column is common code, so this holds for the web app too, where the browser draws no
 * scrollbar over the canvas Compose paints into.
 */
@OptIn(ExperimentalTestApi::class)
class VerticalScrollableColumnTest : FunSpec({

	test("draws a scrollbar thumb at its right edge when its content overflows, in both themes") {
		for (dark in listOf(false, true)) {
			var surface = Color.Unspecified
			runComposeUiTest {
				setContent {
					LumoTheme(isDarkTheme = dark) {
						surface = LumoTheme.colors.surface
						VerticalScrollableColumn(Modifier.size(200.dp).background(surface).testTag("column")) {
							Spacer(Modifier.fillMaxWidth().height(1_000.dp))
						}
					}
				}
				val pixels = onNodeWithTag("column").captureToImage().toPixelMap()
				val edge = pixels[pixels.width - 4, 4]
				withClue("${if (dark) "dark" else "light"} theme: $edge at the top of the right edge, on $surface") {
					edge shouldNotBe surface
				}
			}
		}
	}
})
