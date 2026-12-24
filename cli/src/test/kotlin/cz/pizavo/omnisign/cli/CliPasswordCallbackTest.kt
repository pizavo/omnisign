package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset

/**
 * Verifies that [CliPasswordCallback] lets the JDK's console ask and read where there is one, and otherwise asks on
 * stderr and leaves stdout alone, reading the answer with the terminal's echo off where stdin is a terminal and as a
 * plain line where it is not.
 *
 * The test of the callback made for the CLI's own terminal replaces `System.in`, and runs only where the test JVM has
 * no console, which the callback would read instead.
 */
class CliPasswordCallbackTest : FunSpec({

	val ibm852 = Charset.forName("IBM852")

	/** The request for a token's PIN, as the signing layer makes it. */
	val cardPin = LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT, "Card")

	/** A request for a PIN that names no token, given as both the prompt and its title. */
	val pin = LocalizableText.Literal("PIN")

	/** A request for a password, given as both the prompt and its title. */
	val password = LocalizableText.Literal("Password")

	/** A [StdinEcho] for stdin that is not a terminal. */
	val noTerminal = StdinEcho { null }

	/**
	 * Return a [StdinEcho] for a terminal that adds "off" and "on" to [events] as echo is turned off and back on.
	 */
	fun recordingEcho(events: MutableList<String>) = StdinEcho {
		events += "off"
		AutoCloseable { events += "on" }
	}

	/**
	 * Return an [InputStream] over [text] that adds "read" to [events] for every byte read.
	 */
	fun recordingInput(text: String, events: MutableList<String>): InputStream {
		val bytes = text.byteInputStream()
		return object : InputStream() {

			/** Record the read and return the next byte of [text]. */
			override fun read(): Int {
				events += "read"
				return bytes.read()
			}
		}
	}

	/**
	 * Return a callback that prints to [recorder] and reads [input], through [readConsolePassword] where it is given,
	 * with [echo] for a terminal on stdin, whose charset is [terminalCharset].
	 */
	fun callback(
		recorder: TerminalRecorder,
		input: InputStream,
		readConsolePassword: ((String) -> CharArray?)? = null,
		echo: StdinEcho = noTerminal,
		terminalCharset: Charset = Charsets.UTF_8,
	) = CliPasswordCallback(Terminal(terminalInterface = recorder), readConsolePassword, echo, input, terminalCharset)

	test("the prompt goes to stderr and nothing to stdout") {
		val recorder = TerminalRecorder()
		callback(recorder, "1234\n".byteInputStream()).requestPassword(cardPin, pin) shouldBe
			"1234".sensitive()
		recorder.stderr() shouldBe "Enter PIN for Card: "
		recorder.stdout() shouldBe ""
	}

	test("an empty answer cancels, and so does the end of the input") {
		callback(TerminalRecorder(), "\n".byteInputStream()).requestPassword(pin, pin).shouldBeNull()
		callback(TerminalRecorder(), "".byteInputStream()).requestPassword(pin, pin).shouldBeNull()
	}

	test("each prompt reads one line, without its line break, and leaves the next line for the next prompt") {
		val callback = callback(TerminalRecorder(), "1234\r\nabcd\n".byteInputStream())
		callback.requestPassword(pin, pin) shouldBe "1234".sensitive()
		callback.requestPassword(pin, pin) shouldBe "abcd".sensitive()
	}

	test("a last line without a line break is read as well") {
		callback(TerminalRecorder(), "1234".byteInputStream()).requestPassword(pin, pin) shouldBe "1234".sensitive()
	}

	test("where the JDK provides a console, it shows the prompt and reads the answer, whose characters are wiped") {
		val recorder = TerminalRecorder()
		val input = "wrong\n".byteInputStream()
		val events = mutableListOf<String>()
		val prompts = mutableListOf<String>()
		val chars = "s3cret".toCharArray()
		val console: (String) -> CharArray? = { prompt ->
			prompts += prompt
			chars
		}
		val callback = callback(recorder, input, readConsolePassword = console, echo = recordingEcho(events))
		callback.requestPassword(password, password) shouldBe "s3cret".sensitive()
		prompts shouldContainExactly listOf("Password: ")
		chars.concatToString() shouldBe "      "
		input.read() shouldBe 'w'.code
		events.shouldBeEmpty()
		recorder.output() shouldBe ""
	}

	test("a console that reaches the end of its input cancels") {
		callback(TerminalRecorder(), "1234\n".byteInputStream(), readConsolePassword = { null })
			.requestPassword(pin, pin).shouldBeNull()
	}

	test("where stdin is a terminal without a console, echo is off for the read, and the line is ended on stderr") {
		val recorder = TerminalRecorder()
		val events = mutableListOf<String>()
		val callback = callback(recorder, recordingInput("123\n", events), echo = recordingEcho(events))
		callback.requestPassword(cardPin, pin) shouldBe "123".sensitive()
		events shouldContainExactly listOf("off", "read", "read", "read", "read", "on")
		recorder.stderr() shouldBe "Enter PIN for Card: \n"
		recorder.stdout() shouldBe ""
	}

	test("echo is turned back on and the line ended even when the read fails") {
		val recorder = TerminalRecorder()
		val events = mutableListOf<String>()
		val failing = object : InputStream() {

			/** Fail as a closed stdin would. */
			override fun read(): Int = throw IOException("stdin closed")
		}
		shouldThrow<IOException> {
			callback(recorder, failing, echo = recordingEcho(events)).requestPassword(pin, pin)
		}
		events shouldContainExactly listOf("off", "on")
		recorder.stderr() shouldBe "PIN: \n"
	}

	test("what a terminal sends is decoded in the terminal's charset") {
		val input = ("Řeřicha".toByteArray(ibm852) + "\r\n".toByteArray(ibm852)).inputStream()
		val echo = recordingEcho(mutableListOf())
		val callback = callback(TerminalRecorder(), input, echo = echo, terminalCharset = ibm852)
		callback.requestPassword(password, password) shouldBe "Řeřicha".sensitive()
	}

	test("made for the CLI's terminal, it reads the stdin of the process, a plain stream here, as a line").config(
		enabledIf = { System.console() == null },
	) {
		val stdin = System.`in`
		System.setIn("1234\n".byteInputStream())
		try {
			val recorder = TerminalRecorder()
			CliPasswordCallback(Terminal(terminalInterface = recorder)).requestPassword(pin, pin) shouldBe
				"1234".sensitive()
			recorder.stderr() shouldBe "PIN: "
		} finally {
			System.setIn(stdin)
		}
	}

	test("input that is not a terminal is decoded in the default charset, not the terminal's") {
		val input = "Řeřicha\n".toByteArray(Charset.defaultCharset()).inputStream()
		val callback = callback(TerminalRecorder(), input, terminalCharset = ibm852)
		callback.requestPassword(password, password) shouldBe "Řeřicha".sensitive()
	}

	test("a terminal's charset is the one that stdin.encoding names, or the default charset where it is unsupported") {
		val original = System.getProperty("stdin.encoding")
		try {
			System.setProperty("stdin.encoding", "IBM852")
			stdinCharset() shouldBe ibm852
			System.setProperty("stdin.encoding", "x-no-such-charset")
			stdinCharset() shouldBe Charset.defaultCharset()
		} finally {
			when (original) {
				null -> System.clearProperty("stdin.encoding")
				else -> System.setProperty("stdin.encoding", original)
			}
		}
	}
})
