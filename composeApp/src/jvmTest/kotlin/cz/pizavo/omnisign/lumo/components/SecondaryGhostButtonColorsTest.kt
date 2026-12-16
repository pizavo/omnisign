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
 * Checks, in both themes, the colours of an enabled [ButtonVariant.SecondaryGhost] button. Its label stands out from
 * the surface and the background at 4.5:1 or more, as WCAG asks of text, at least as well as the theme's secondary
 * colour, in which the light theme drew it at 1.7:1, and more than a disabled button's label, so that the button does
 * not look disabled. It keeps no fill and no outline.
 */
@OptIn(ExperimentalTestApi::class)
class SecondaryGhostButtonColorsTest : FunSpec({

	for (dark in listOf(false, true)) {
		val themeName = if (dark) "dark" else "light"

		test("in the $themeName theme an enabled SecondaryGhost button's label stands out, with no fill or outline") {
			var theme: Colors? = null
			var colors: ButtonColors? = null
			runComposeUiTest {
				setContent {
					LumoTheme(isDarkTheme = dark) {
						theme = LumoTheme.colors
						colors = buttonStyleFor(ButtonVariant.SecondaryGhost).colors
					}
				}
				waitForIdle()
			}
			val palette = theme.shouldNotBeNull()
			val button = colors.shouldNotBeNull()
			val label = button.contentColor

			withClue("label $label against the surface ${palette.surface}") {
				contrastOn(label, palette.surface) shouldBeGreaterThanOrEqual 4.5
				contrastOn(label, palette.surface) shouldBeGreaterThanOrEqual
					contrastOn(palette.secondary, palette.surface)
				contrastOn(label, palette.surface) shouldBeGreaterThan
					contrastOn(button.disabledContentColor, palette.surface)
			}
			withClue("label $label against the background ${palette.background}") {
				contrastOn(label, palette.background) shouldBeGreaterThanOrEqual 4.5
			}
			button.containerColor shouldBe palette.transparent
			button.borderColor shouldBe palette.transparent
		}
	}
})
