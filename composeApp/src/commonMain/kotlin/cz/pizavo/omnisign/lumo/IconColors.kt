package cz.pizavo.omnisign.lumo

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Theme-aware tint colors for specific icon types.
 *
 * Keeps icon colors decoupled from semantic palette roles like `warning` or `error`,
 * so each icon category can evolve independently.
 */
@Immutable
data class IconColors(
    val folder: Color,
    val trustQualified: Color,
    val trustQualifiedQscd: Color,
    val euStars: Color,
    val certSigningKey: Color,
    val certIntermediate: Color,
    val certRoot: Color,
    val certConnector: Color,
)
