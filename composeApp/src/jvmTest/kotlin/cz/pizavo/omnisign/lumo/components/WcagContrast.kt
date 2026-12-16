package cz.pizavo.omnisign.lumo.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

/**
 * The WCAG contrast ratio of [color], as it shows when drawn over [background], and [background]: from 1, for a
 * colour that does not show, to 21 for black on white.
 */
internal fun contrastOn(color: Color, background: Color): Double {
	val (darker, lighter) = listOf(color.compositeOver(background).luminance(), background.luminance()).sorted()
	return (lighter + 0.05) / (darker + 0.05)
}
