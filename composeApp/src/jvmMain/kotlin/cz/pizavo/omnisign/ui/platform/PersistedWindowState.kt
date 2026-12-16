package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.window.WindowPlacement

/**
 * Persisted snapshot of the desktop window geometry and placement.
 *
 * Stores the last known *floating* (non-maximized) dimensions so the window
 * can be restored correctly regardless of whether it was closed while
 * maximized.
 *
 * @property width  Floating window width in density-independent pixels.
 * @property height Floating window height in density-independent pixels.
 * @property x      Floating window X position in density-independent pixels.
 * @property y      Floating window Y position in density-independent pixels.
 * @property placement Window placement at the time the application was closed.
 */
data class PersistedWindowState(
	val width: Float,
	val height: Float,
	val x: Float,
	val y: Float,
	val placement: WindowPlacement,
)
