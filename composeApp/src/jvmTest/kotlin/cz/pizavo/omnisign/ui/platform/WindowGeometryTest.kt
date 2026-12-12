package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.awt.Rectangle

/**
 * Unit tests for the geometry the desktop window is saved and opened with: a window that is minimised, maximised or
 * full screen records none, and a saved position from which the window could not be dragged, its title bar being
 * off every connected screen, gives way to the platform's default.
 */
class WindowGeometryTest : FunSpec({

	val laptop = Rectangle(0, 0, 1920, 1080)
	val dock = Rectangle(1920, 0, 2560, 1440)

	test("a window floating on screen records its size and position") {
		val state = WindowState(position = WindowPosition(120.dp, 80.dp), size = DpSize(1000.dp, 700.dp))

		state.floatingGeometry() shouldBe (DpSize(1000.dp, 700.dp) to WindowPosition(120.dp, 80.dp))
	}

	test("a minimised window records nothing, as Windows parks it off screen") {
		val state = WindowState(isMinimized = true, position = WindowPosition((-32000).dp, (-32000).dp))

		state.floatingGeometry() shouldBe null
	}

	test("a maximised or full-screen window records nothing") {
		for (placement in listOf(WindowPlacement.Maximized, WindowPlacement.Fullscreen)) {
			WindowState(placement = placement).floatingGeometry() shouldBe null
		}
	}

	test("a position saved on a screen that is still connected is kept") {
		saved(x = 2400f, y = 200f).reachablePosition(listOf(laptop, dock)) shouldBe WindowPosition(2400.dp, 200.dp)
	}

	test("a position saved on a screen that is no longer connected gives way to the platform's default") {
		saved(x = 2400f, y = 200f).reachablePosition(listOf(laptop)) shouldBe WindowPosition.PlatformDefault
	}

	test("the position Windows parks a minimised window at gives way to the platform's default") {
		saved(x = -32000f, y = -32000f).reachablePosition(listOf(laptop)) shouldBe WindowPosition.PlatformDefault
	}

	test("a window snapped to a screen's edge keeps its position, though its invisible borders stick out") {
		saved(x = -7f, y = 0f).reachablePosition(listOf(laptop)) shouldBe WindowPosition((-7).dp, 0.dp)
	}

	test("a window with half its title bar above the screen keeps its position") {
		saved(x = 200f, y = -20f).reachablePosition(listOf(laptop)) shouldBe WindowPosition(200.dp, (-20).dp)
	}

	test("a window whose title bar is mostly above every screen gives way to the platform's default") {
		saved(x = 200f, y = -30f).reachablePosition(listOf(laptop)) shouldBe WindowPosition.PlatformDefault
	}

	test("a window with only a sliver of its title bar on a screen gives way to the platform's default") {
		saved(x = 1880f, y = 200f).reachablePosition(listOf(laptop)) shouldBe WindowPosition.PlatformDefault
	}

	test("a window narrower than the stretch of title bar asked for keeps its position when it is all on screen") {
		val narrow = saved(x = 1840f, y = 200f, width = 80f)

		narrow.reachablePosition(listOf(laptop)) shouldBe WindowPosition(1840.dp, 200.dp)
	}
})

/**
 * A geometry saved for a window floating at [x], [y], [width] dp wide and 700 dp high.
 */
private fun saved(x: Float, y: Float, width: Float = 1000f) = PersistedWindowState(
	width = width, height = 700f, x = x, y = y, placement = WindowPlacement.Floating,
)
