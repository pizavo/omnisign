package cz.pizavo.omnisign.lumo

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.components.ButtonDefaults
import cz.pizavo.omnisign.lumo.components.CheckboxDefaults
import cz.pizavo.omnisign.lumo.components.RadioButtonDefaults
import cz.pizavo.omnisign.lumo.components.SwitchDefaults
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextFieldDefaults
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull

/**
 * Checks, in both themes, the colours in which the controls of a read-only form, which are disabled, are drawn
 * against the surface of the dialog or card they sit on. The marks that tell the value of a checkbox, switch or radio
 * button, and disabled text, stand out at 3:1 or more, as WCAG asks of the parts of a control that convey its state.
 * The fills and outlines of disabled controls stand out at 1.3:1 or more, about Material's disabled containers, yet
 * less than an enabled control's outline.
 */
@OptIn(ExperimentalTestApi::class)
class DisabledColorsTest : FunSpec({

	/**
	 * The WCAG contrast ratio of [color], as it shows when drawn over [background], and [background]: from 1, for a
	 * colour that does not show, such as a transparent one, to 21 for black on white.
	 */
	fun contrastOn(color: Color, background: Color): Double {
		val (darker, lighter) = listOf(color.compositeOver(background).luminance(), background.luminance()).sorted()
		return (lighter + 0.05) / (darker + 0.05)
	}

	/** Asserts that the colour [drawn] holds under [name], drawn over [against], shows against it at [ratio] or more. */
	fun standsOut(drawn: Map<String, Color>, name: String, against: Color, ratio: Double) {
		val color = drawn.getValue(name)
		withClue("$name, $color against $against") { contrastOn(color, against) shouldBeGreaterThanOrEqual ratio }
	}

	/**
	 * Composes [read] in the light and then the dark theme, and hands the theme's colours and the named colours
	 * [read] took from a control to [check], under a clue naming the theme.
	 */
	fun inBothThemes(read: @Composable () -> Map<String, Color>, check: (Colors, Map<String, Color>) -> Unit) {
		for (dark in listOf(false, true)) {
			var theme: Colors? = null
			var drawn: Map<String, Color> = emptyMap()
			runComposeUiTest {
				setContent {
					LumoTheme(isDarkTheme = dark) {
						theme = LumoTheme.colors
						drawn = read()
					}
				}
				waitForIdle()
			}
			withClue(if (dark) "dark theme" else "light theme") { check(theme.shouldNotBeNull(), drawn) }
		}
	}

	test("disabled text stands out from the surface at 3:1 or more") {
		inBothThemes({ mapOf("disabled text" to LumoTheme.colors.textDisabled) }) { theme, drawn ->
			standsOut(drawn, "disabled text", theme.surface, 3.0)
		}
	}

	test("a read-only checkbox shows its value: box and outline stand out from the surface, the tick from the box") {
		inBothThemes({
			val colors = CheckboxDefaults.colors()
			mapOf(
				"checked box" to colors.boxColor(enabled = false, state = ToggleableState.On).value,
				"indeterminate box" to colors.boxColor(enabled = false, state = ToggleableState.Indeterminate).value,
				"checked outline" to colors.borderColor(enabled = false, state = ToggleableState.On).value,
				"unchecked outline" to colors.borderColor(enabled = false, state = ToggleableState.Off).value,
				"tick" to colors.checkmarkColor(ToggleableState.On),
			)
		}) { theme, drawn ->
			for (mark in listOf("checked box", "indeterminate box", "checked outline", "unchecked outline")) {
				standsOut(drawn, mark, theme.surface, 3.0)
			}
			standsOut(drawn, "tick", drawn.getValue("checked box"), 3.0)
		}
	}

	test("a read-only switch shows its value: its outline stands out, on or off, and so does its thumb") {
		inBothThemes({
			val colors = SwitchDefaults.colors()
			mapOf(
				"outline when on" to colors.borderColor(enabled = false, checked = true),
				"outline when off" to colors.borderColor(enabled = false, checked = false),
				"thumb when off" to colors.thumbColor(enabled = false, checked = false),
				"thumb icon when off" to colors.iconColor(enabled = false, checked = false),
				"thumb when on" to colors.thumbColor(enabled = false, checked = true),
				"track when on" to colors.trackColor(enabled = false, checked = true),
			)
		}) { theme, drawn ->
			for (mark in listOf("outline when on", "outline when off", "thumb when off")) {
				standsOut(drawn, mark, theme.surface, 3.0)
			}
			standsOut(drawn, "thumb icon when off", drawn.getValue("thumb when off"), 3.0)
			standsOut(drawn, "thumb when on", drawn.getValue("track when on"), 1.5)
		}
	}

	test("a read-only radio button shows its value: it stands out from the surface, selected or not") {
		inBothThemes({
			val colors = RadioButtonDefaults.colors()
			mapOf(
				"selected" to colors.radioColor(enabled = false, selected = true).value,
				"not selected" to colors.radioColor(enabled = false, selected = false).value,
			)
		}) { theme, drawn ->
			standsOut(drawn, "selected", theme.surface, 3.0)
			standsOut(drawn, "not selected", theme.surface, 3.0)
		}
	}

	test("a read-only field shows its label and value, and its underline, fainter than an enabled field's") {
		inBothThemes({
			val colors = UnderlinedTextFieldDefaults.colors()
			val source = remember { MutableInteractionSource() }
			mapOf(
				"label" to colors.labelColor(enabled = false, isError = false, source).value,
				"value" to colors.textColor(enabled = false, isError = false, source).value,
				"underline" to colors.containerOutlineColor(enabled = false, isError = false, source).value,
				"enabled underline" to colors.containerOutlineColor(enabled = true, isError = false, source).value,
			)
		}) { theme, drawn ->
			standsOut(drawn, "label", theme.surface, 3.0)
			standsOut(drawn, "value", theme.surface, 3.0)
			standsOut(drawn, "underline", theme.surface, 1.3)
			withClue("underline against the enabled underline") {
				contrastOn(drawn.getValue("underline"), theme.surface) shouldBeLessThan
					contrastOn(drawn.getValue("enabled underline"), theme.surface)
			}
		}
	}

	test("a disabled button's fill, or outline, stays visible on the surface") {
		inBothThemes({
			mapOf(
				"filled button" to ButtonDefaults.primaryFilled().colors.disabledContainerColor,
				"outlined button" to ButtonDefaults.primaryOutlined().colors.disabledBorderColor.shouldNotBeNull(),
			)
		}) { theme, drawn ->
			standsOut(drawn, "filled button", theme.surface, 1.3)
			standsOut(drawn, "outlined button", theme.surface, 1.3)
		}
	}
})
