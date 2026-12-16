package cz.pizavo.omnisign.lumo.components

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.Color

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
