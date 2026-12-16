package cz.pizavo.omnisign.lumo.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Tests for the caret of a [Tooltip]: one put beside its anchor, as the sidebars put theirs, points at the anchor from
 * the edge that faces it, level with the anchor's middle, on whichever side the tooltip ends up, and one put above its
 * anchor still points down at it from its bottom edge.
 */
@OptIn(ExperimentalTestApi::class)
class TooltipCaretTest : FunSpec({

	val window = IntSize(800, 600)
	val bubble = Size(60f, 20f)

	/** The caret corners of a tooltip of [bubble] at [placement] of an anchor with [anchor] bounds, in [direction]. */
	fun corners(
		placement: TooltipPlacement,
		anchor: Rect,
		direction: LayoutDirection = LayoutDirection.Ltr,
		windowSize: IntSize = window,
	): List<Offset>? = sideCaretCorners(
		placement = placement,
		layoutDirection = direction,
		anchorBounds = anchor,
		tooltipSize = bubble,
		windowSize = windowSize,
		caretWidthPx = 12,
		caretHeightPx = 6,
		spacingPx = 4,
	)

	/** The corners of a caret on the bubble's left edge, pointing left, with its tip at the height [middle]. */
	fun pointingLeft(middle: Float) = listOf(Offset(0f, middle - 6f), Offset(-6f, middle), Offset(0f, middle + 6f))

	/** The corners of a caret on the bubble's right edge, pointing right, with its tip at the height [middle]. */
	fun pointingRight(middle: Float) = listOf(Offset(60f, middle - 6f), Offset(66f, middle), Offset(60f, middle + 6f))

	val nearLeftEdge = Rect(8f, 100f, 48f, 140f)
	val nearRightEdge = Rect(740f, 100f, 780f, 140f)

	test("a tooltip placed above its anchor leaves its caret to the bottom or top edge") {
		corners(TooltipPlacement.Top, nearLeftEdge).shouldBeNull()
	}

	test("a tooltip at the end of its anchor points left at it, level with its middle") {
		corners(TooltipPlacement.End, nearLeftEdge) shouldBe pointingLeft(10f)
	}

	test("a tooltip at the start of its anchor points right at it") {
		corners(TooltipPlacement.Start, nearRightEdge) shouldBe pointingRight(10f)
	}

	test("a tooltip that does not fit at the end of its anchor sits at its start and points right") {
		corners(TooltipPlacement.End, nearRightEdge) shouldBe pointingRight(10f)
	}

	test("a tooltip that does not fit at the start of its anchor sits at its end and points left") {
		corners(TooltipPlacement.Start, nearLeftEdge) shouldBe pointingLeft(10f)
	}

	test("a tooltip that just fits beside its anchor stays on the side asked for") {
		corners(TooltipPlacement.End, Rect(696f, 100f, 736f, 140f)) shouldBe pointingLeft(10f)
		corners(TooltipPlacement.Start, Rect(64f, 100f, 104f, 140f)) shouldBe pointingRight(10f)
	}

	test("a tooltip a pixel too wide for the side asked for sits on the other one") {
		corners(TooltipPlacement.End, Rect(697f, 100f, 737f, 140f)) shouldBe pointingRight(10f)
		corners(TooltipPlacement.Start, Rect(63f, 100f, 103f, 140f)) shouldBe pointingLeft(10f)
	}

	test("a tooltip with room on both sides of its anchor sits on the side asked for") {
		val middle = Rect(380f, 100f, 420f, 140f)
		corners(TooltipPlacement.End, middle) shouldBe pointingLeft(10f)
		corners(TooltipPlacement.Start, middle) shouldBe pointingRight(10f)
	}

	test("right to left, a tooltip at the end of its anchor sits on its left and one at its start on its right") {
		val middle = Rect(380f, 100f, 420f, 140f)
		corners(TooltipPlacement.End, middle, LayoutDirection.Rtl) shouldBe pointingRight(10f)
		corners(TooltipPlacement.Start, middle, LayoutDirection.Rtl) shouldBe pointingLeft(10f)
	}

	test("right to left, a tooltip that does not fit on the side asked for sits on the other one") {
		corners(TooltipPlacement.End, nearLeftEdge, LayoutDirection.Rtl) shouldBe pointingLeft(10f)
		corners(TooltipPlacement.Start, nearRightEdge, LayoutDirection.Rtl) shouldBe pointingRight(10f)
	}

	test("a tooltip the window keeps from centring on its anchor still points at the anchor's middle") {
		corners(TooltipPlacement.End, Rect(8f, 0f, 48f, 10f)) shouldBe pointingLeft(5f)
		corners(TooltipPlacement.End, Rect(8f, 590f, 48f, 600f)) shouldBe pointingLeft(15f)
	}

	test("a tooltip taller than its window points at the anchor from the window's top") {
		corners(TooltipPlacement.End, Rect(8f, 0f, 48f, 10f), windowSize = IntSize(800, 10)) shouldBe pointingLeft(5f)
	}

	/**
	 * Shows a white tooltip that holds a 60 × 20 dp box, with no shadow, at [placement] of a 40 dp anchor at [anchorX]
	 * and [anchorY] on a black 400 × 300 dp scene, and hands [check] the scene as drawn and the bounds of the bubble
	 * and the anchor in the window.
	 */
	fun showTooltip(
		placement: TooltipPlacement,
		anchorX: Int,
		anchorY: Int,
		check: ComposeUiTest.(scene: PixelMap, bubble: Rect, anchor: Rect) -> Unit,
	) {
		runComposeUiTest {
			setContent {
				Scene(placement, anchorX, anchorY)
			}
			waitForIdle()
			val bubbleBounds = onNodeWithTag("bubble", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
			val anchorBounds = onNodeWithTag("anchor", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
			check(onNodeWithTag("scene").captureToImage().toPixelMap(), bubbleBounds, anchorBounds)
		}
	}

	/** Whether the pixel at [x] and [y] is the tooltip's white rather than the scene's black. */
	fun PixelMap.isWhite(x: Float, y: Float): Boolean = this[x.toInt(), y.toInt()].red > 0.5f

	test("a tooltip at the end of its anchor draws its caret on its left edge, at the anchor, and none beneath it") {
		showTooltip(TooltipPlacement.End, anchorX = 8, anchorY = 100) { scene, bubble, anchor ->
			val middle = anchor.center.y
			withClue("bubble $bubble, anchor $anchor") {
				scene.isWhite(bubble.left - 2f, middle) shouldBe true
				scene.isWhite(bubble.left - 2f, middle - 6f) shouldBe false
				scene.isWhite(bubble.left - 2f, middle + 6f) shouldBe false
				scene.isWhite(bubble.left + 20f, bubble.bottom + 2f) shouldBe false
			}
		}
	}

	test("a tooltip at the start of its anchor draws its caret on its right edge, at the anchor") {
		showTooltip(TooltipPlacement.Start, anchorX = 300, anchorY = 100) { scene, bubble, anchor ->
			val middle = anchor.center.y
			withClue("bubble $bubble, anchor $anchor") {
				scene.isWhite(bubble.right + 2f, middle) shouldBe true
				scene.isWhite(bubble.right + 2f, middle - 6f) shouldBe false
				scene.isWhite(bubble.left - 2f, middle) shouldBe false
			}
		}
	}

	test("a tooltip above its anchor draws its caret beneath it, pointing down at the anchor") {
		showTooltip(TooltipPlacement.Top, anchorX = 150, anchorY = 150) { scene, bubble, anchor ->
			withClue("bubble $bubble, anchor $anchor") {
				scene.isWhite(anchor.center.x, bubble.bottom + 2f) shouldBe true
				scene.isWhite(bubble.left - 2f, bubble.center.y) shouldBe false
			}
		}
	}
})

/**
 * A black 400 × 300 dp scene with a 40 dp anchor at [anchorX] and [anchorY] whose white tooltip, without a shadow and
 * holding a 60 × 20 dp box, shows at [placement] of it from the start.
 */
@Composable
private fun Scene(placement: TooltipPlacement, anchorX: Int, anchorY: Int) {
	Box(Modifier.size(400.dp, 300.dp).background(Color.Black).testTag("scene")) {
		Box(Modifier.offset(anchorX.dp, anchorY.dp)) {
			TooltipBox(
				positionProvider = rememberTooltipPositionProvider(placement),
				tooltip = {
					Tooltip(
						modifier = Modifier.testTag("bubble"),
						containerColor = Color.White,
						shadowElevation = 0.dp,
						placement = placement,
					) {
						Box(Modifier.size(60.dp, 20.dp))
					}
				},
				state = rememberTooltipState(initialIsVisible = true, isPersistent = true),
			) {
				Box(Modifier.size(40.dp).testTag("anchor"))
			}
		}
	}
}
