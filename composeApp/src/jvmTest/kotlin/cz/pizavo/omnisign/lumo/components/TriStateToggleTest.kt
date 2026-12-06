package cz.pizavo.omnisign.lumo.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlin.math.abs

/**
 * UI tests for [TriStateToggle]: a disabled toggle still shows, and reports, which of its segments is
 * selected, in the colors given for a disabled selected segment and with every segment's icon visible,
 * and only an enabled toggle reports a click, on a segment that is not selected.
 */
@OptIn(ExperimentalTestApi::class)
class TriStateToggleTest : FunSpec({

	/** The segment for [state] as rendered. */
	fun ComposeUiTest.segment(state: TriToggleState): PixelMap =
		onNodeWithContentDescription(state.name).captureToImage().toPixelMap()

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
	fun ComposeUiTest.segmentBackground(state: TriToggleState): Color = segment(state).background()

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

	test("a disabled toggle reports its selected segment as selected, and every segment as disabled") {
		runComposeUiTest {
			setContent {
				LumoTheme { TriStateToggle(state = TriToggleState.ENABLED, onStateChange = {}, enabled = false) }
			}
			onNodeWithContentDescription(TriToggleState.ENABLED.name).assertIsSelected().assertIsNotEnabled()
			onNodeWithContentDescription(TriToggleState.INHERIT.name).assertIsNotSelected().assertIsNotEnabled()
			onNodeWithContentDescription(TriToggleState.DISABLED.name).assertIsNotSelected().assertIsNotEnabled()
		}
	}

	test("an enabled toggle reports a click on another segment and none on the selected one") {
		val changes = mutableListOf<TriToggleState>()
		runComposeUiTest {
			setContent {
				LumoTheme { TriStateToggle(state = TriToggleState.INHERIT, onStateChange = { changes += it }) }
			}
			onNodeWithContentDescription(TriToggleState.INHERIT.name)
				.assertIsSelected().assertIsEnabled().performClick()
			onNodeWithContentDescription(TriToggleState.ENABLED.name)
				.assertIsNotSelected().assertIsEnabled().performClick()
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
			onNodeWithContentDescription(TriToggleState.DISABLED.name).performClick()
			onNodeWithContentDescription(TriToggleState.ENABLED.name).performClick()
		}
		changes.shouldBeEmpty()
	}
})
