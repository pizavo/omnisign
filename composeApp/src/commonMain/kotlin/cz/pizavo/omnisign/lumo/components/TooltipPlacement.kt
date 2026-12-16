package cz.pizavo.omnisign.lumo.components

/**
 * Preferred edge on which a tooltip should appear relative to its anchor.
 */
enum class TooltipPlacement {
	/** Above the anchor (default behaviour). */
	Top,
	
	/** To the trailing side of the anchor (right in LTR). */
	End,
	
	/** To the leading side of the anchor (left in LTR). */
	Start,
}
