package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.TerminalRecorder
import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix.Termios
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Verifies that [stdinEchoFor] picks the [StdinEcho] that fits Mordant's terminal interface and the operating system.
 */
class StdinEchoTest : FunSpec({

	test("Mordant's POSIX interface gets the echo that changes the termios settings") {
		val posix = FakePosixTerminalInterface(Termios(0u, 0u, 0u, 0u, ByteArray(32)), terminal = true)
		stdinEchoFor(posix, "Linux").shouldBeInstanceOf<PosixStdinEcho>()
	}

	test("Windows gets the echo that changes the console mode") {
		stdinEchoFor(TerminalRecorder(), "Windows 11").shouldBeInstanceOf<WindowsStdinEcho>()
	}

	test("an interface that cannot reach the terminal on another system has no echo to turn off") {
		stdinEchoFor(TerminalRecorder(), "Linux").turnOff().shouldBeNull()
	}
})
