package cz.pizavo.omnisign.lumo.components

import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.tristate_disable
import omnisign.composeapp.generated.resources.tristate_enable
import omnisign.composeapp.generated.resources.tristate_inherit
import org.jetbrains.compose.resources.StringResource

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
