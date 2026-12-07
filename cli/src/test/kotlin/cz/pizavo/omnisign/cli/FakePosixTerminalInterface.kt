package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix
import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix.Termios
import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix.TermiosConstants

/**
 * A Mordant [TerminalInterfacePosix] with Linux's termios flags, whose stdin has the settings [termios] and is a
 * terminal where [terminal] is true, and which records every setting written to stdin in [written].
 *
 * @param termios The settings of stdin.
 * @param terminal Whether stdin is a terminal.
 */
class FakePosixTerminalInterface(var termios: Termios, private val terminal: Boolean) : TerminalInterfacePosix() {

	/** Every setting written to stdin, in order. */
	val written = mutableListOf<Termios>()

	override val termiosConstants: TermiosConstants get() = LinuxTermiosConstants

	override fun getStdinTermios(): Termios = termios

	override fun setStdinTermios(termios: Termios) {
		written += termios
		this.termios = termios
	}

	override fun isatty(fd: Int): Boolean = terminal

	override fun readRawByte(): Int? = null
}
