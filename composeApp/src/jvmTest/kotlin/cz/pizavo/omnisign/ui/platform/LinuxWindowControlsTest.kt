package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.lumo.LumoTheme
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.awt.Frame
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import java.util.Locale

/**
 * UI tests for [LinuxWindowControls]: its buttons, which show icons alone, have names in the app's language, and each
 * button does what its name says. The button in the middle is named for what it does next, which changes with the
 * window, also when the window manager changes it. A mock stands in for the window, so none is shown.
 */
@OptIn(ExperimentalTestApi::class)
class LinuxWindowControlsTest : FunSpec({

	/**
	 * Show the buttons of [window] with the app in [language], and run [check] on them.
	 */
	fun showControls(window: Frame, language: String, check: ComposeUiTest.() -> Unit) {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides language) {
						LumoTheme { LinuxWindowControls(window) }
					}
				}
				check()
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	/** The names of the buttons that minimize, maximize, restore and close the window, in one language. */
	data class Names(val minimize: String, val maximize: String, val restore: String, val close: String)

	val names = mapOf(
		"en" to Names("Minimize", "Maximize", "Restore", "Close"),
		"cs" to Names("Minimalizovat", "Maximalizovat", "Obnovit", "Zavřít"),
		"sk" to Names("Minimalizovať", "Maximalizovať", "Obnoviť", "Zavrieť"),
	)

	for ((language, name) in names) {
		test("the buttons are named in the app's language, and each does what its name says: $language") {
			val window = mockk<Frame>(relaxed = true)
			val listener = slot<WindowStateListener>()
			every { window.extendedState } returns Frame.NORMAL
			every { window.addWindowStateListener(capture(listener)) } returns Unit

			showControls(window, language) {
				onNodeWithContentDescription(name.minimize).performClick()
				verify(exactly = 1) { window.extendedState = Frame.ICONIFIED }

				onNodeWithContentDescription(name.close).performClick()
				verify(exactly = 1) { window.dispatchEvent(match { it.id == WindowEvent.WINDOW_CLOSING }) }

				onAllNodesWithContentDescription(name.restore).assertCountEquals(0)
				onNodeWithContentDescription(name.maximize).performClick()
				verify(exactly = 1) { window.extendedState = Frame.MAXIMIZED_BOTH }

				runOnIdle {
					listener.captured.windowStateChanged(
						WindowEvent(window, WindowEvent.WINDOW_STATE_CHANGED, Frame.NORMAL, Frame.MAXIMIZED_BOTH),
					)
				}
				onAllNodesWithContentDescription(name.maximize).assertCountEquals(0)
				onNodeWithContentDescription(name.restore).performClick()
				verify(exactly = 1) { window.extendedState = Frame.NORMAL }
			}
		}
	}

	test("a window that is maximized already is offered to be restored") {
		val window = mockk<Frame>(relaxed = true)
		every { window.extendedState } returns Frame.MAXIMIZED_BOTH

		showControls(window, "cs") {
			onAllNodesWithContentDescription("Obnovit").fetchSemanticsNodes().size shouldBe 1
			onAllNodesWithContentDescription("Maximalizovat").assertCountEquals(0)
		}
	}
})
