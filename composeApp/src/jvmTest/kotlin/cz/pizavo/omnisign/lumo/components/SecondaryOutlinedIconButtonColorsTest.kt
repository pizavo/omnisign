package cz.pizavo.omnisign.lumo.components

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.Colors
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Checks, in both themes, the colours of an enabled [IconButtonVariant.SecondaryOutlined] icon button. Its icon stands
 * out from the surface and the background at 4.5:1 or more, at least as well as the theme's secondary colour, in
 * which the light theme drew it at 1.7:1, and more than a disabled button's icon, so that the button does not look
 * disabled. Its outline stays in the secondary colour.
 */
@OptIn(ExperimentalTestApi::class)
class SecondaryOutlinedIconButtonColorsTest : FunSpec({

	for (dark in listOf(false, true)) {
		val themeName = if (dark) "dark" else "light"

		test("in the $themeName theme an enabled SecondaryOutlined icon button's icon stands out, in an outline") {
			var theme: Colors? = null
			var colors: IconButtonColors? = null
			runComposeUiTest {
				setContent {
					LumoTheme(isDarkTheme = dark) {
						theme = LumoTheme.colors
						colors = IconButtonDefaults.styleFor(
							IconButtonVariant.SecondaryOutlined,
							IconButtonDefaults.ButtonSquareShape,
						).colors
					}
				}
				waitForIdle()
			}
			val palette = theme.shouldNotBeNull()
			val button = colors.shouldNotBeNull()
			val icon = button.contentColor

			withClue("icon $icon against the surface ${palette.surface}") {
				contrastOn(icon, palette.surface) shouldBeGreaterThanOrEqual 4.5
				contrastOn(icon, palette.surface) shouldBeGreaterThanOrEqual
					contrastOn(palette.secondary, palette.surface)
				contrastOn(icon, palette.surface) shouldBeGreaterThan
					contrastOn(button.disabledContentColor, palette.surface)
			}
			withClue("icon $icon against the background ${palette.background}") {
				contrastOn(icon, palette.background) shouldBeGreaterThanOrEqual 4.5
			}
			button.borderColor shouldBe palette.secondary
		}
	}
})
