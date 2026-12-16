package cz.pizavo.omnisign.lumo.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.Colors
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.jetbrains.compose.resources.getString
import java.util.Locale
import kotlin.math.abs

/**
 * UI tests for [TriStateToggle]: a disabled toggle still shows, and reports, which of its segments is
 * selected, in the colors given for a disabled selected segment and with every segment's icon visible,
 * and only an enabled toggle reports a click, on a segment that is not selected. The segments are the radio
 * buttons of one group, and those of an enabled toggle show keyboard focus and answer Enter. The icon of a
 * selected segment stands out against its background, and each segment is described, and its tooltip worded,
 * in the user's language.
 */
@OptIn(ExperimentalTestApi::class)
class TriStateToggleTest : FunSpec({

	/** The segment for [state] as rendered, found by its label in the JVM's default language. */
	suspend fun ComposeUiTest.segment(state: TriToggleState): PixelMap =
		onNodeWithContentDescription(getString(state.label)).captureToImage().toPixelMap()

	/** The color of a rendered segment just below its top edge, where its background shows. */
	fun PixelMap.background(): Color = this[width / 2, 1]

	/** Whether this color differs from [other] by more than a tenth in any channel, alpha included. */
	fun Color.differsFrom(other: Color): Boolean =
		abs(red - other.red) > 0.1f || abs(green - other.green) > 0.1f || abs(blue - other.blue) > 0.1f ||
				abs(alpha - other.alpha) > 0.1f

	/** Whether a pixel in the middle of a rendered segment, where its icon sits, matches [predicate]. */
	fun PixelMap.hasIconPixel(predicate: (Color) -> Boolean): Boolean {
		val margin = width / 4
		return (margin until width - margin).any { x ->
			(margin until height - margin).any { y -> predicate(this[x, y]) }
		}
	}

	/** Whether the middle of a rendered segment, where its icon sits, clearly differs from its background. */
	fun PixelMap.showsIcon(): Boolean {
		val background = background()
		return hasIconPixel { it.differsFrom(background) }
	}

	/** The background color of the segment for [state]. */
	suspend fun ComposeUiTest.segmentBackground(state: TriToggleState): Color = segment(state).background()

	/** The WCAG contrast ratio of two opaque colors, from 1 for the same luminance to 21 for black on white. */
	fun contrast(first: Color, second: Color): Double {
		val (darker, lighter) = listOf(first.luminance(), second.luminance()).sorted()
		return (lighter + 0.05) / (darker + 0.05)
	}

	/** The theme's colors and the colors [read] builds for the toggle in it, in the dark theme if [dark]. */
	fun colorsIn(dark: Boolean, read: @Composable () -> TriStateToggleColors): Pair<Colors, TriStateToggleColors> {
		var theme: Colors? = null
		var colors: TriStateToggleColors? = null
		runComposeUiTest {
			setContent {
				LumoTheme(isDarkTheme = dark) {
					theme = LumoTheme.colors
					colors = read()
				}
			}
			waitForIdle()
		}
		return theme.shouldNotBeNull() to colors.shouldNotBeNull()
	}

	test("a disabled toggle shows the icon of every segment, in both themes") {
		listOf(false, true).forEach { dark ->
			TriToggleState.entries.forEach { selected ->
				runComposeUiTest {
					setContent {
						LumoTheme(isDarkTheme = dark) {
							TriStateToggle(state = selected, onStateChange = {}, enabled = false)
						}
					}
					TriToggleState.entries.forEach { shown ->
						withClue("dark theme: $dark, selected: $selected, segment: $shown") {
							segment(shown).showsIcon() shouldBe true
						}
					}
				}
			}
		}
	}

	test("a disabled toggle fills its selected segment apart from the others, in both themes") {
		listOf(false, true).forEach { dark ->
			TriToggleState.entries.forEach { selected ->
				runComposeUiTest {
					setContent {
						LumoTheme(isDarkTheme = dark) {
							TriStateToggle(state = selected, onStateChange = {}, enabled = false)
						}
					}
					val others = TriToggleState.entries - selected
					withClue("dark theme: $dark, selected: $selected") {
						segmentBackground(selected) shouldNotBe segmentBackground(others[0])
						segmentBackground(others[0]) shouldBe segmentBackground(others[1])
					}
				}
			}
		}
	}

	test("a disabled toggle draws its selected segment in the colors given for that, and an enabled one does not") {
		listOf(false, true).forEach { enabled ->
			runComposeUiTest {
				setContent {
					LumoTheme {
						TriStateToggle(
							state = TriToggleState.ENABLED,
							onStateChange = {},
							enabled = enabled,
							colors = TriStateToggleDefaults.colors(
								disabledSelectedBg = Color.Black,
								disabledSelectedIcon = Color.Red,
							),
						)
					}
				}
				val selected = segment(TriToggleState.ENABLED)
				withClue("enabled: $enabled") {
					selected.background().differsFrom(Color.Black) shouldBe enabled
					selected.hasIconPixel { it.red > 0.5f && it.green < 0.1f && it.blue < 0.1f } shouldBe !enabled
				}
			}
		}
	}

	test("a selected segment's icon is the theme's black or white, whichever stands out more, at 3:1 or more") {
		listOf(false, true).forEach { dark ->
			val (theme, colors) = colorsIn(dark) { TriStateToggleDefaults.colors() }
			TriToggleState.entries.forEach { segment ->
				val background = colors.selectedBackground(enabled = true, segment = segment)
				val icon = colors.selectedIcon(enabled = true, segment = segment)
				withClue("dark theme: $dark, segment: $segment, icon: $icon, background: $background") {
					icon shouldBe listOf(theme.black, theme.white).maxBy { contrast(it, background) }
					contrast(icon, background) shouldBeGreaterThanOrEqual 3.0
				}
			}
		}
	}

	test("a selected segment's icon follows a background given for it, and an icon color given for it is kept") {
		val (_, followed) = colorsIn(dark = false) {
			TriStateToggleDefaults.colors(
				selectedDisabledBg = Color.White,
				selectedInheritBg = Color(0xFF202020),
				selectedEnabledBg = Color(0xFF0000A0),
			)
		}
		val (_, given) = colorsIn(dark = false) {
			TriStateToggleDefaults.colors(
				selectedDisabledIcon = Color.Red,
				selectedInheritIcon = Color.Green,
				selectedEnabledIcon = Color.Blue,
			)
		}
		followed.selectedIcon(enabled = true, segment = TriToggleState.DISABLED) shouldBe Color.Black
		followed.selectedIcon(enabled = true, segment = TriToggleState.INHERIT) shouldBe Color.White
		followed.selectedIcon(enabled = true, segment = TriToggleState.ENABLED) shouldBe Color.White
		given.selectedIcon(enabled = true, segment = TriToggleState.DISABLED) shouldBe Color.Red
		given.selectedIcon(enabled = true, segment = TriToggleState.INHERIT) shouldBe Color.Green
		given.selectedIcon(enabled = true, segment = TriToggleState.ENABLED) shouldBe Color.Blue
	}

	test("a disabled toggle reports its selected segment as selected, and every segment as disabled") {
		runComposeUiTest {
			setContent {
				LumoTheme { TriStateToggle(state = TriToggleState.ENABLED, onStateChange = {}, enabled = false) }
			}
			onNodeWithContentDescription(getString(TriToggleState.ENABLED.label))
				.assertIsSelected().assertIsNotEnabled()
			onNodeWithContentDescription(getString(TriToggleState.INHERIT.label))
				.assertIsNotSelected().assertIsNotEnabled()
			onNodeWithContentDescription(getString(TriToggleState.DISABLED.label))
				.assertIsNotSelected().assertIsNotEnabled()
		}
	}

	test("an enabled toggle reports a click on another segment and none on the selected one") {
		val changes = mutableListOf<TriToggleState>()
		runComposeUiTest {
			setContent {
				LumoTheme { TriStateToggle(state = TriToggleState.INHERIT, onStateChange = { changes += it }) }
			}
			onNodeWithContentDescription(getString(TriToggleState.INHERIT.label))
				.assertIsSelected().assertIsEnabled().performClick()
			onNodeWithContentDescription(getString(TriToggleState.ENABLED.label))
				.assertIsNotSelected().assertIsEnabled().performClick()
		}
		changes shouldBe listOf(TriToggleState.ENABLED)
	}

	test("each segment is a radio button of the toggle's selectable group, whether the toggle is enabled or not") {
		val radioButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
		val inGroup = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
		listOf(true, false).forEach { enabled ->
			runComposeUiTest {
				setContent {
					LumoTheme { TriStateToggle(state = TriToggleState.INHERIT, onStateChange = {}, enabled = enabled) }
				}
				TriToggleState.entries.forEach { segment ->
					withClue("enabled: $enabled, segment: $segment") {
						onNodeWithContentDescription(getString(segment.label)).assert(radioButton).assert(inGroup)
					}
				}
			}
		}
	}

	test("every segment of an enabled toggle shows keyboard focus, and Enter on an unselected one selects it") {
		val changes = mutableListOf<TriToggleState>()
		runComposeUiTest {
			setContent {
				LumoTheme { TriStateToggle(state = TriToggleState.INHERIT, onStateChange = { changes += it }) }
			}
			TriToggleState.entries.forEach { segment ->
				val unfocused = segmentBackground(segment)
				onNodeWithContentDescription(getString(segment.label)).requestFocus().assertIsFocused()
				waitForIdle()
				withClue("segment: $segment") { segmentBackground(segment) shouldNotBe unfocused }
			}
			onNodeWithContentDescription(getString(TriToggleState.INHERIT.label))
				.requestFocus()
				.performKeyInput { pressKey(Key.Enter) }
			onNodeWithContentDescription(getString(TriToggleState.ENABLED.label))
				.requestFocus()
				.performKeyInput { pressKey(Key.Enter) }
		}
		changes shouldBe listOf(TriToggleState.ENABLED)
	}

	test("a disabled toggle reports no click") {
		val changes = mutableListOf<TriToggleState>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					TriStateToggle(state = TriToggleState.INHERIT, onStateChange = { changes += it }, enabled = false)
				}
			}
			onNodeWithContentDescription(getString(TriToggleState.DISABLED.label)).performClick()
			onNodeWithContentDescription(getString(TriToggleState.ENABLED.label)).performClick()
		}
		changes.shouldBeEmpty()
	}

	test("in Czech, the segments are described and their tooltips worded in Czech") {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides "cs") {
						LumoTheme { TriStateToggle(state = TriToggleState.INHERIT, onStateChange = {}) }
					}
				}
				onNodeWithContentDescription("Zakázat").assertIsNotSelected()
				onNodeWithContentDescription("Převzít").assertIsSelected()
				onNodeWithContentDescription("Povolit").assertIsNotSelected().performMouseInput { enter(center) }
				waitForIdle()
				onNodeWithText("Povolit").assertIsDisplayed()
			}
		} finally {
			Locale.setDefault(locale)
		}
	}
})
