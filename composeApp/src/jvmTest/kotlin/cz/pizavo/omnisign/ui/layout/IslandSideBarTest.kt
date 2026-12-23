package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.TooltipDefaults
import cz.pizavo.omnisign.lumo.components.TooltipPlacement
import cz.pizavo.omnisign.ui.model.SidePanel
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.sidepanel_profiles
import omnisign.composeapp.generated.resources.sidepanel_profiles_cd
import omnisign.composeapp.generated.resources.sidepanel_signature
import omnisign.composeapp.generated.resources.sidepanel_signature_cd
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [IslandSideBar]: the tooltip that names a sidebar icon shows beside it and points at it with a caret
 * on the edge that faces it, in the left sidebar and in the right one, and a side without panels has no strip.
 */
@OptIn(ExperimentalTestApi::class)
class IslandSideBarTest : FunSpec({

	val padding = TooltipDefaults.PlainTooltipHorizontalPadding.value

	/**
	 * Hovers the icon described as [description] in a sidebar of [panel] alone, whose tooltips show at [placement],
	 * set at [alignment] of a black scene, and hands [check] the scene as drawn with the tooltip open, the bounds of
	 * the icon and those of the tooltip's text, [label], in the window.
	 */
	fun hoverIcon(
		panel: SidePanel,
		placement: TooltipPlacement,
		alignment: Alignment,
		description: String,
		label: String,
		check: (scene: PixelMap, icon: Rect, text: Rect) -> Unit,
	) {
		runComposeUiTest {
			setContent {
				LumoTheme(isDarkTheme = false) {
					Box(
						modifier = Modifier.size(400.dp, 300.dp).background(Color.Black).testTag("scene"),
						contentAlignment = alignment,
					) {
						IslandSideBar(
							panels = listOf(panel),
							activePanel = null,
							onPanelToggle = {},
							tooltipPlacement = placement,
						)
					}
				}
			}
			onNodeWithContentDescription(description).performMouseInput { enter(center) }
			waitForIdle()
			val icon = onNodeWithContentDescription(description, useUnmergedTree = true).fetchSemanticsNode()
			val text = onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
			check(onNodeWithTag("scene").captureToImage().toPixelMap(), icon.boundsInWindow, text.boundsInWindow)
		}
	}

	/** Whether the pixel at [x] and [y] is the tooltip's white rather than the scene's black. */
	fun PixelMap.isWhite(x: Float, y: Float): Boolean = this[x.toInt(), y.toInt()].red > 0.5f

	test("the left sidebar's tooltip shows to the right of its icon and points left at it") {
		val description = getString(Res.string.sidepanel_signature_cd)
		val label = getString(Res.string.sidepanel_signature)
		hoverIcon(
			SidePanel.Signature, TooltipPlacement.End, Alignment.TopStart, description, label,
		) { scene, icon, text ->
			val bubbleLeft = text.left - padding
			withClue("icon $icon, tooltip text $text") {
				(bubbleLeft > icon.right) shouldBe true
				scene.isWhite(bubbleLeft - 2f, icon.center.y) shouldBe true
				scene.isWhite(bubbleLeft - 2f, icon.center.y - 6f) shouldBe false
			}
		}
	}

	test("the right sidebar's tooltip shows to the left of its icon and points right at it") {
		val description = getString(Res.string.sidepanel_profiles_cd)
		val label = getString(Res.string.sidepanel_profiles)
		hoverIcon(
			SidePanel.Profiles, TooltipPlacement.Start, Alignment.TopEnd, description, label,
		) { scene, icon, text ->
			val bubbleRight = text.right + padding
			withClue("icon $icon, tooltip text $text") {
				(bubbleRight < icon.left) shouldBe true
				scene.isWhite(bubbleRight + 2f, icon.center.y) shouldBe true
				scene.isWhite(bubbleRight + 2f, icon.center.y - 6f) shouldBe false
			}
		}
	}

	test("a side without panels takes no width, and one with a panel takes the width of the strip") {
		runComposeUiTest {
			setContent {
				LumoTheme(isDarkTheme = false) {
					Row(Modifier.size(400.dp, 300.dp)) {
						Box(Modifier.testTag("empty side")) {
							IslandSideBar(panels = emptyList(), activePanel = null, onPanelToggle = {})
						}
						Box(Modifier.testTag("side of one")) {
							IslandSideBar(panels = listOf(SidePanel.Profiles), activePanel = null, onPanelToggle = {})
						}
					}
				}
			}

			onNodeWithTag("empty side").assertWidthIsEqualTo(0.dp)
			onNodeWithTag("side of one").assertWidthIsEqualTo(SideBarWidth)
		}
	}
})
