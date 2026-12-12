package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import java.awt.Desktop
import java.awt.desktop.QuitStrategy

/**
 * Unit tests for [closeWindowsOnQuit], run against a stand-in for the desktop, so that no test changes how the
 * machine running it quits its apps.
 */
class CloseWindowsOnQuitTest : FunSpec({

	test("where the system supports a quit strategy, as macOS does, quitting closes the windows") {
		val desktop = mockk<Desktop>()
		every { desktop.isSupported(Desktop.Action.APP_QUIT_STRATEGY) } returns true
		justRun { desktop.setQuitStrategy(any()) }

		closeWindowsOnQuit(desktop)

		verify(exactly = 1) { desktop.setQuitStrategy(QuitStrategy.CLOSE_ALL_WINDOWS) }
	}

	test("where it does not, nothing is set") {
		val desktop = mockk<Desktop>()
		every { desktop.isSupported(any()) } returns false
		justRun { desktop.setQuitStrategy(any()) }

		closeWindowsOnQuit(desktop)

		verify(exactly = 0) { desktop.setQuitStrategy(any()) }
	}
})
