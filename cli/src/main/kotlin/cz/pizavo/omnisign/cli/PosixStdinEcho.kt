package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix

/**
 * [StdinEcho] for Linux and macOS, which clears the `ECHO` flag in the termios settings of stdin, as `stty -echo` does,
 * and leaves line editing and Ctrl+C as they are.
 *
 * @param terminalInterface Mordant's POSIX terminal interface, which reads and writes the settings of stdin.
 */
internal class PosixStdinEcho(private val terminalInterface: TerminalInterfacePosix) : StdinEcho {

	/**
	 * Clear `ECHO` where stdin is a terminal.
	 *
	 * @return What puts back the settings that stdin had, or `null` where stdin is not a terminal.
	 */
	override fun turnOff(): AutoCloseable? {
		if (!terminalInterface.stdinInteractive()) return null
		val original = terminalInterface.getStdinTermios()
		val echo = terminalInterface.termiosConstants.ECHO
		terminalInterface.setStdinTermios(original.copy(lflag = original.lflag and echo.inv()))
		return AutoCloseable { terminalInterface.setStdinTermios(original) }
	}
}
