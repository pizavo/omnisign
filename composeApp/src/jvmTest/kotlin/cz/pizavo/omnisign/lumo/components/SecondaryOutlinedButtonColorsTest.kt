package cz.pizavo.omnisign.lumo.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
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
 * Checks, in both themes, the colours of an enabled [ButtonVariant.SecondaryOutlined] button, the variant of Cancel and
 * the like. Its label stands out from the surface and the background at 4.5:1 or more, as WCAG asks of text, at least
 * as well as the theme's secondary colour, in which the light theme drew it at 1.7:1, and more than a disabled
 * button's label, so that the button does not look disabled. Its outline stays in the secondary colour.
 */
@OptIn(ExperimentalTestApi::class)
class SecondaryOutlinedButtonColorsTest : FunSpec({

	/**
	 * The WCAG contrast ratio of [color], as it shows when drawn over [background], and [background]: from 1, for a
	 * colour that does not show, to 21 for black on white.
	 */
	fun contrastOn(color: Color, background: Color): Double {
		val (darker, lighter) = listOf(color.compositeOver(background).luminance(), background.luminance()).sorted()
		return (lighter + 0.05) / (darker + 0.05)
	}

	for (dark in listOf(false, true)) {
		val themeName = if (dark) "dark" else "light"

		test("in the $themeName theme an enabled SecondaryOutlined button's label stands out, in a secondary outline") {
			var theme: Colors? = null
			var colors: ButtonColors? = null
			runComposeUiTest {
				setContent {
					LumoTheme(isDarkTheme = dark) {
						theme = LumoTheme.colors
						colors = buttonStyleFor(ButtonVariant.SecondaryOutlined).colors
					}
				}
				waitForIdle()
			}
			val palette = theme.shouldNotBeNull()
			val button = colors.shouldNotBeNull()
			val label = button.contentColor

			withClue("label $label against the surface ${palette.surface}") {
				contrastOn(label, palette.surface) shouldBeGreaterThanOrEqual 4.5
				contrastOn(label, palette.surface) shouldBeGreaterThanOrEqual contrastOn(palette.secondary, palette.surface)
				contrastOn(label, palette.surface) shouldBeGreaterThan
					contrastOn(button.disabledContentColor, palette.surface)
			}
			withClue("label $label against the background ${palette.background}") {
				contrastOn(label, palette.background) shouldBeGreaterThanOrEqual 4.5
			}
			button.borderColor shouldBe palette.secondary
		}
	}
})
