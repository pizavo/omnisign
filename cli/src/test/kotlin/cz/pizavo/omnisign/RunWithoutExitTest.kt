package cz.pizavo.omnisign

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Verifies that [runWithoutExit] runs the root command as Clikt's `main` does, printing the error a mistyped option
 * makes, but hands the status the command ends with on as a [ProgramResult] instead of ending the process, so that
 * [main] stops Koin, which logs out the PKCS#11 tokens the command unlocked, before it ends the process with that
 * status ([exitStatusOf]).
 *
 * The root command is a small one of the spec's own, whose terminal is a [TerminalRecorder]; a fault that let it end
 * the process would end the test JVM, so the faults are checked by handing no status on.
 */
class RunWithoutExitTest : FunSpec({

	/** A root command with one flag, which runs [action] and prints to [recorder]. */
	fun commandRunning(recorder: TerminalRecorder = TerminalRecorder(AnsiLevel.NONE), action: () -> Unit = {}) =
		object : CliktCommand(name = "omnisign") {
			init {
				context { terminal = Terminal(terminalInterface = recorder) }
			}

			val flag by option("--flag").flag()

			override fun run() = action()
		}

	test("a command that returns ends with no status handed on") {
		var ran = false

		runWithoutExit(commandRunning { ran = true }, arrayOf("--flag"))

		ran shouldBe true
	}

	test("a command that fails hands its status on instead of ending the process") {
		val failure = shouldThrow<ProgramResult> {
			runWithoutExit(commandRunning { throw ProgramResult(3) }, emptyArray())
		}

		failure.statusCode shouldBe 3
	}

	test("a mistyped option is reported, and its status handed on") {
		val recorder = TerminalRecorder(AnsiLevel.NONE)

		val failure = shouldThrow<ProgramResult> {
			runWithoutExit(commandRunning(recorder), arrayOf("--no-such-option"))
		}

		failure.statusCode shouldBe 1
		recorder.stderr() shouldContain "no such option --no-such-option"
	}

	test("the status a failing command hands on is the one the process exits with") {
		val status = exitStatusOf(arrayOf("sign"), out = {}, err = {}) {
			runWithoutExit(commandRunning { throw ProgramResult(2) }, emptyArray())
		}

		status shouldBe 2
	}
})
