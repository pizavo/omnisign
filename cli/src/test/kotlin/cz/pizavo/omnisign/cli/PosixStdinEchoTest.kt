package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.terminalinterface.TerminalInterfacePosix.Termios
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that [PosixStdinEcho] clears only the `ECHO` flag of a terminal on stdin and puts back the settings it had,
 * and leaves stdin that is not a terminal alone.
 */
class PosixStdinEchoTest : FunSpec({

	/**
	 * Return the settings of a terminal that echoes, with `ICANON`, `ISIG` and `IEXTEN` set beside `ECHO`.
	 */
	fun echoing() = Termios(iflag = 0x0500u, oflag = 0x0005u, cflag = 0x00BFu, lflag = 0x8A3Bu, cc = ByteArray(32))

	test("where stdin is a terminal, only ECHO is cleared, and the settings it had are put back") {
		val original = echoing()
		val terminal = FakePosixTerminalInterface(original, terminal = true)
		val restore = PosixStdinEcho(terminal).turnOff().shouldNotBeNull()
		terminal.termios shouldBe original.copy(lflag = 0x8A33u)
		restore.close()
		terminal.termios shouldBe original
	}

	test("where stdin is not a terminal, its settings stay as they are") {
		val terminal = FakePosixTerminalInterface(echoing(), terminal = false)
		PosixStdinEcho(terminal).turnOff().shouldBeNull()
		terminal.written.shouldBeEmpty()
	}
})
