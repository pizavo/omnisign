package cz.pizavo.omnisign.ui.platform

import java.awt.Desktop
import java.awt.desktop.QuitStrategy

/**
 * Makes quitting the app the ways macOS offers, by Cmd+Q, by Quit in the app menu or the Dock, or by logging out,
 * close its windows as their close buttons do, rather than end the process at once, as the JDK does by default.
 * Each window's close handler then runs, so the window's size, position and placement are saved. Nothing is set
 * where [desktop] has no quit strategy to set, as everywhere but on macOS.
 */
fun closeWindowsOnQuit(desktop: Desktop) {
	if (desktop.isSupported(Desktop.Action.APP_QUIT_STRATEGY)) {
		desktop.setQuitStrategy(QuitStrategy.CLOSE_ALL_WINDOWS)
	}
}
