package cz.pizavo.omnisign.lumo.components

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.foundation.ripple
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.icon_check
import omnisign.composeapp.generated.resources.icon_slash
import omnisign.composeapp.generated.resources.icon_x
import omnisign.composeapp.generated.resources.tristate_disable
import omnisign.composeapp.generated.resources.tristate_enable
import omnisign.composeapp.generated.resources.tristate_inherit
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Possible states for the [TriStateToggle].
 *
 * @property label The name of the state in the user's language, which its segment shows in its tooltip and gives
 *   assistive technology as its description.
 */
enum class TriToggleState(val label: StringResource) {
	/**
	 * Explicitly disabled — overrides the inherited value to off.
	 */
	DISABLED(Res.string.tristate_disable),

	/**
	 * Inherits the value from the parent (global) configuration.
	 */
	INHERIT(Res.string.tristate_inherit),

	/**
	 * Explicitly enabled — overrides the inherited value to on.
	 */
	ENABLED(Res.string.tristate_enable),
}

/**
 * A segmented three-position toggle control (Disable / Inherit / Enable).
 *
 * Rendered as three adjacent segments, each containing an icon:
 * - Left (✕): [TriToggleState.DISABLED] — red when selected.
 * - Center (/): [TriToggleState.INHERIT] — neutral when selected.
 * - Right (✓): [TriToggleState.ENABLED] — green when selected.
 *
 * The selected segment shows a vivid background color with its icon, by default, in the theme's black
 * or white, whichever stands out more against that color; unselected segments use a muted background
 * with a dimmed icon.
 *
 * While [enabled] is `false`, the selected segment stays filled, in the theme's disabled colors, and
 * the others are greyed out, so a read-only or forced toggle still shows its value; the segments then
 * show no tooltips. The segments are the radio buttons of one selectable group: each reports to
 * accessibility services whether it is selected and, while [enabled] is `false`, that it is disabled.
 * While [enabled], every segment, the selected one included, takes keyboard focus and shows it, as a
 * hover or press shows, with the theme's ripple; a click, or Enter or Space, on an unselected segment
 * selects it.
 *
 * @param state Current toggle state.
 * @param onStateChange Callback invoked when the user selects a new state.
 * @param modifier Modifier applied to the toggle root.
 * @param enabled Whether the toggle accepts user input.
 * @param colors Color configuration for the toggle.
 */
@Composable
fun TriStateToggle(
	state: TriToggleState,
	onStateChange: (TriToggleState) -> Unit,
	modifier: Modifier = Modifier,
	enabled: Boolean = true,
	colors: TriStateToggleColors = TriStateToggleDefaults.colors(),
) {
	Row(
		modifier = modifier.selectableGroup(),
		horizontalArrangement = Arrangement.spacedBy(TriStateToggleDefaults.SegmentGap),
	) {
		TriToggleState.entries.forEach { segmentState ->
			val isSelected = state == segmentState
			val shape = when (segmentState) {
				TriToggleState.DISABLED -> TriStateToggleDefaults.StartShape
				TriToggleState.INHERIT -> TriStateToggleDefaults.MiddleShape
				TriToggleState.ENABLED -> TriStateToggleDefaults.EndShape
			}
			val bgColor = if (isSelected) {
				colors.selectedBackground(enabled, segmentState)
			} else {
				colors.unselectedBackground(enabled)
			}
			val iconTint = if (isSelected) {
				colors.selectedIcon(enabled, segmentState)
			} else {
				colors.unselectedIcon(enabled, segmentState)
			}
			val label = stringResource(segmentState.label)

			val segment = @Composable {
				Box(
					modifier = Modifier
						.size(TriStateToggleDefaults.SegmentSize)
						.clip(shape)
						.background(bgColor)
						.selectable(
							selected = isSelected,
							interactionSource = remember { MutableInteractionSource() },
							indication = ripple(),
							enabled = enabled,
							role = Role.RadioButton,
						) { if (!isSelected) onStateChange(segmentState) },
					contentAlignment = Alignment.Center,
				) {
					Icon(
						painter = segmentState.icon(),
						contentDescription = label,
						modifier = Modifier.size(TriStateToggleDefaults.IconSize),
						tint = iconTint,
					)
				}
			}

			if (enabled) {
				TooltipBox(
					tooltip = { Tooltip { Text(text = label) } },
					state = rememberTooltipState(),
				) { segment() }
			} else {
				segment()
			}
		}
	}
}

/**
 * Resolve the icon painter for a [TriToggleState] segment.
 */
@Composable
private fun TriToggleState.icon(): Painter = when (this) {
	TriToggleState.DISABLED -> painterResource(Res.drawable.icon_x)
	TriToggleState.INHERIT -> painterResource(Res.drawable.icon_slash)
	TriToggleState.ENABLED -> painterResource(Res.drawable.icon_check)
}

/**
 * Default dimensions and factory for [TriStateToggle] colors.
 */
object TriStateToggleDefaults {
	/** Size of each segment box. */
	val SegmentSize = 28.dp

	/** Icon size within each segment. */
	val IconSize = 16.dp

	/** Gap between adjacent segments. */
	val SegmentGap = 2.dp

	/** Corner radius for the rounded outer edges. */
	private val CornerRadius = 6.dp

	/** Shape for the left (DISABLED) segment. */
	val StartShape = RoundedCornerShape(topStart = CornerRadius, bottomStart = CornerRadius)

	/** Shape for the center (INHERIT) segment. */
	val MiddleShape = RoundedCornerShape(0.dp)

	/** Shape for the right (ENABLED) segment. */
	val EndShape = RoundedCornerShape(topEnd = CornerRadius, bottomEnd = CornerRadius)

	/**
	 * Create a [TriStateToggleColors] with Lumo theme defaults.
	 *
	 * @param selectedDisabledBg Background when DISABLED is selected.
	 * @param selectedInheritBg Background when INHERIT is selected.
	 * @param selectedEnabledBg Background when ENABLED is selected.
	 * @param unselectedBg Background for unselected segments.
	 * @param selectedDisabledIcon Icon color when DISABLED is selected, by default the theme's black or white,
	 *   whichever stands out more against [selectedDisabledBg].
	 * @param selectedInheritIcon Icon color when INHERIT is selected, by default the theme's black or white,
	 *   whichever stands out more against [selectedInheritBg].
	 * @param selectedEnabledIcon Icon color when ENABLED is selected, by default the theme's black or white,
	 *   whichever stands out more against [selectedEnabledBg].
	 * @param unselectedDisabledIcon Icon color for the unselected DISABLED segment.
	 * @param unselectedInheritIcon Icon color for the unselected INHERIT segment.
	 * @param unselectedEnabledIcon Icon color for the unselected ENABLED segment.
	 * @param disabledStateBg Background of an unselected segment when the whole toggle is non-interactive.
	 * @param disabledStateIcon Icon color of an unselected segment when the whole toggle is non-interactive.
	 * @param disabledSelectedBg Background of the selected segment when the whole toggle is
	 *   non-interactive, which sets it apart from the others so that the toggle still shows its value.
	 * @param disabledSelectedIcon Icon color of the selected segment when the whole toggle is non-interactive.
	 */
	@Composable
	fun colors(
		selectedDisabledBg: Color = LumoTheme.colors.error,
		selectedInheritBg: Color = LumoTheme.colors.secondary,
		selectedEnabledBg: Color = LumoTheme.colors.success,
		unselectedBg: Color = LumoTheme.colors.outline,
		selectedDisabledIcon: Color = iconColorOn(selectedDisabledBg),
		selectedInheritIcon: Color = iconColorOn(selectedInheritBg),
		selectedEnabledIcon: Color = iconColorOn(selectedEnabledBg),
		unselectedDisabledIcon: Color = LumoTheme.colors.error,
		unselectedInheritIcon: Color = LumoTheme.colors.textSecondary,
		unselectedEnabledIcon: Color = LumoTheme.colors.success,
		disabledStateBg: Color = LumoTheme.colors.disabled,
		disabledStateIcon: Color = LumoTheme.colors.onDisabled,
		disabledSelectedBg: Color = LumoTheme.colors.onDisabled,
		disabledSelectedIcon: Color = LumoTheme.colors.white,
	): TriStateToggleColors =
		TriStateToggleColors(
			selectedDisabledBg = selectedDisabledBg,
			selectedInheritBg = selectedInheritBg,
			selectedEnabledBg = selectedEnabledBg,
			unselectedBg = unselectedBg,
			selectedDisabledIcon = selectedDisabledIcon,
			selectedInheritIcon = selectedInheritIcon,
			selectedEnabledIcon = selectedEnabledIcon,
			unselectedDisabledIcon = unselectedDisabledIcon,
			unselectedInheritIcon = unselectedInheritIcon,
			unselectedEnabledIcon = unselectedEnabledIcon,
			disabledStateBg = disabledStateBg,
			disabledStateIcon = disabledStateIcon,
			disabledSelectedBg = disabledSelectedBg,
			disabledSelectedIcon = disabledSelectedIcon,
		)

	/**
	 * The theme's black or white, whichever has the higher contrast against [background], so that an icon drawn on
	 * it stands out.
	 */
	@Composable
	private fun iconColorOn(background: Color): Color {
		val black = LumoTheme.colors.black
		val white = LumoTheme.colors.white
		return if (contrast(black, background) >= contrast(white, background)) black else white
	}

	/**
	 * The WCAG contrast ratio of two opaque colors: from 1, for two of the same luminance, to 21 for black and white.
	 */
	private fun contrast(first: Color, second: Color): Float {
		val firstLuminance = first.luminance() + 0.05f
		val secondLuminance = second.luminance() + 0.05f
		return maxOf(firstLuminance, secondLuminance) / minOf(firstLuminance, secondLuminance)
	}
}

/**
 * Color configuration for the [TriStateToggle] segments.
 */
@Immutable
class TriStateToggleColors(
	private val selectedDisabledBg: Color,
	private val selectedInheritBg: Color,
	private val selectedEnabledBg: Color,
	private val unselectedBg: Color,
	private val selectedDisabledIcon: Color,
	private val selectedInheritIcon: Color,
	private val selectedEnabledIcon: Color,
	private val unselectedDisabledIcon: Color,
	private val unselectedInheritIcon: Color,
	private val unselectedEnabledIcon: Color,
	private val disabledStateBg: Color,
	private val disabledStateIcon: Color,
	private val disabledSelectedBg: Color,
	private val disabledSelectedIcon: Color,
) {
	/**
	 * Resolve the background color for a selected segment.
	 */
	@Stable
	internal fun selectedBackground(enabled: Boolean, segment: TriToggleState): Color =
		if (!enabled) disabledSelectedBg
		else when (segment) {
			TriToggleState.DISABLED -> selectedDisabledBg
			TriToggleState.INHERIT -> selectedInheritBg
			TriToggleState.ENABLED -> selectedEnabledBg
		}

	/**
	 * Resolve the background color for an unselected segment.
	 */
	@Stable
	internal fun unselectedBackground(enabled: Boolean): Color =
		if (!enabled) disabledStateBg else unselectedBg

	/**
	 * Resolve the icon tint for a selected segment.
	 */
	@Stable
	internal fun selectedIcon(enabled: Boolean, segment: TriToggleState): Color =
		if (!enabled) disabledSelectedIcon
		else when (segment) {
			TriToggleState.DISABLED -> selectedDisabledIcon
			TriToggleState.INHERIT -> selectedInheritIcon
			TriToggleState.ENABLED -> selectedEnabledIcon
		}

	/**
	 * Resolve the icon tint for an unselected segment.
	 */
	@Stable
	internal fun unselectedIcon(enabled: Boolean, segment: TriToggleState): Color =
		if (!enabled) disabledStateIcon
		else when (segment) {
			TriToggleState.DISABLED -> unselectedDisabledIcon
			TriToggleState.INHERIT -> unselectedInheritIcon
			TriToggleState.ENABLED -> unselectedEnabledIcon
		}
}

@Preview
@Composable
private fun TriStateTogglePreview() {
	LumoTheme {
		Column(modifier = Modifier.padding(16.dp)) {
			TriStateToggle(state = TriToggleState.ENABLED, onStateChange = {})
			Spacer(modifier = Modifier.size(8.dp))
			TriStateToggle(state = TriToggleState.DISABLED, onStateChange = {})
			Spacer(modifier = Modifier.size(8.dp))
			TriStateToggle(state = TriToggleState.INHERIT, onStateChange = {})
			Spacer(modifier = Modifier.size(8.dp))
			TriStateToggle(state = TriToggleState.ENABLED, onStateChange = {}, enabled = false)
		}
	}
}
