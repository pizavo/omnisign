package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import java.awt.Rectangle
import kotlin.math.roundToInt

private const val GRIP_HEIGHT = 40

private const val MIN_GRIP_WIDTH = 100

/**
 * The size and position of this window while it floats on screen, to be saved as the geometry it is restored to, or
 * `null` while it is maximised, full screen or minimised, when its size and position are not its own: Windows parks
 * a minimised window off screen.
 */
fun WindowState.floatingGeometry(): Pair<DpSize, WindowPosition>? =
	if (placement == WindowPlacement.Floating && !isMinimized) size to position else null

/**
 * The position to open a window with this saved geometry at: the saved one, if the window's top edge, the title bar
 * it is dragged by, would be on one of [screens] there, or [WindowPosition.PlatformDefault] if not, as after the
 * monitor the window was on was disconnected.
 *
 * The top 40 dp of the window have to overlap one screen by at least 100 dp across, or by the whole width of a
 * narrower window, and by at least half their height, so that a window snapped to a screen's edge, whose invisible
 * borders stick out a few pixels past it, opens where it was.
 *
 * @param screens The bounds of the screens connected now, in the coordinates the saved position is in.
 */
fun PersistedWindowState.reachablePosition(screens: List<Rectangle>): WindowPosition {
	val grip = Rectangle(x.roundToInt(), y.roundToInt(), width.roundToInt(), GRIP_HEIGHT)
	val minWidth = minOf(MIN_GRIP_WIDTH, grip.width)
	val reachable = screens.any { screen ->
		val overlap = screen.intersection(grip)
		overlap.width >= minWidth && overlap.height >= GRIP_HEIGHT / 2
	}
	return if (reachable) WindowPosition(x.dp, y.dp) else WindowPosition.PlatformDefault
}
