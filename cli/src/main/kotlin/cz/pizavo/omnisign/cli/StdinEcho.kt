package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.TerminalInterface
import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix

/**
 * Turns off the echo of what is typed into a terminal on stdin, so that a secret can be read without showing it.
 *
 * The JDK hides what is typed only through its [java.io.Console], which it provides only where stdout is a terminal as
 * well. [CliPasswordCallback] turns echo off with this where stdin is a terminal but stdout is redirected.
 */
internal fun interface StdinEcho {

	/**
	 * Turn echo off where stdin is a terminal.
	 *
	 * @return What turns echo back on, or `null` where stdin is not a terminal or its echo cannot be turned off.
	 */
	fun turnOff(): AutoCloseable?
}

/**
 * Return the [StdinEcho] for this platform: [PosixStdinEcho], which changes the termios settings through
 * [terminalInterface], on Linux and macOS, and [WindowsStdinEcho], which changes the console mode, on Windows. With
 * Mordant's fallback interface, which cannot reach the terminal, there is no echo to turn off.
 *
 * @param terminalInterface The terminal interface that Mordant chose for the CLI's terminal.
 * @param osName The name of the operating system, as the `os.name` system property gives it.
 */
internal fun stdinEchoFor(
	terminalInterface: TerminalInterface,
	osName: String = System.getProperty("os.name"),
): StdinEcho = when {
	terminalInterface is TerminalInterfacePosix -> PosixStdinEcho(terminalInterface)
	osName.startsWith("Windows") -> WindowsStdinEcho()
	else -> StdinEcho { null }
}
