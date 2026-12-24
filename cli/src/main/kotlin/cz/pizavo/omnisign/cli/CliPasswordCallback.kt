package cz.pizavo.omnisign.cli

import com.github.ajalt.mordant.terminal.Terminal
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.platform.PasswordCallback
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset

/**
 * CLI implementation of [PasswordCallback], which asks for a password or PIN and reads the answer from stdin without
 * showing it.
 *
 * Where the JDK provides a [java.io.Console], which it does only where stdin and stdout are both a terminal, the
 * console shows the prompt and reads the answer through [java.io.Console.readPassword], so that the prompt stays on
 * the terminal even when stderr goes to a file. Otherwise the prompt goes to stderr, so that it neither ends up in
 * what `--json` prints nor disappears into a pipe or a file that stdout is redirected to. Where stdin is a terminal
 * but stdout is not, [echo] turns the terminal's echo off for the read, and the line that the hidden Enter did not end
 * is ended on stderr. Input that does not come from a terminal, such as a pipe, is read as a line in the JVM's default
 * charset.
 *
 * @param terminal Mordant terminal shared with the rest of the CLI output.
 * @param readConsolePassword Shows the prompt it is given and reads a password through the JDK's console, or is `null`
 * where there is no console.
 * @param echo Turns off the echo of a terminal on stdin.
 * @param input The standard input.
 * @param terminalCharset The charset in which a terminal on stdin sends what is typed, given by `stdin.encoding`.
 */
class CliPasswordCallback internal constructor(
	private val terminal: Terminal,
	private val readConsolePassword: ((String) -> CharArray?)?,
	private val echo: StdinEcho,
	private val input: InputStream,
	private val terminalCharset: Charset,
) : PasswordCallback {

	/**
	 * Create the callback for [terminal] and the process's own standard input.
	 *
	 * @param terminal Mordant terminal shared with the rest of the CLI output.
	 */
	constructor(terminal: Terminal) : this(
		terminal,
		System.console()?.let { console -> { prompt -> console.readPassword("%s", prompt) } },
		stdinEchoFor(terminal.terminalInterface),
		System.`in`,
		stdinCharset(),
	)

	/**
	 * Prompt for a password or PIN, through the console where there is one and on stderr otherwise, and read it
	 * without showing it.
	 *
	 * @param prompt Message displayed, in English, before the input.
	 * @param title Ignored for CLI; present for interface compatibility.
	 * @return The entered value, or `null` if the user cancelled (empty input or EOF).
	 */
	override fun requestPassword(prompt: LocalizableText, title: LocalizableText): Sensitive<String>? =
		readAnswer("${prompt.english()}: ")?.takeIf { it.isNotEmpty() }?.sensitive()

	/**
	 * Show [prompt] and read one line of input: through the console where there is one, with echo off where stdin is
	 * a terminal without one, and as it comes otherwise.
	 *
	 * @param prompt The text shown before the input.
	 * @return The line, or `null` at the end of the input.
	 */
	private fun readAnswer(prompt: String): String? {
		readConsolePassword?.let { read ->
			val chars = read(prompt) ?: return null
			return chars.concatToString().also { chars.fill(' ') }
		}
		terminal.print(prompt, stderr = true)
		val echoOff = echo.turnOff()?.let(::RestoreOnExit) ?: return input.readLine(Charset.defaultCharset())
		try {
			return input.readLine(terminalCharset)
		} finally {
			echoOff.close()
			terminal.println(stderr = true)
		}
	}
}

/**
 * Return the charset in which a terminal on stdin sends what is typed: the one that `stdin.encoding` names, or the
 * JVM's default charset where the JVM does not support that one.
 */
internal fun stdinCharset(): Charset =
	Charset.forName(System.getProperty("stdin.encoding", Charsets.UTF_8.name()), Charset.defaultCharset())

/**
 * Read one line, byte by byte so that nothing after it is consumed, and decode it with [charset].
 *
 * @param charset The charset of the line.
 * @return The line without its line break, or `null` at the end of the stream.
 */
private fun InputStream.readLine(charset: Charset): String? {
	val bytes = ByteArrayOutputStream()
	while (true) {
		val byte = read()
		if (byte == -1 && bytes.size() == 0) return null
		if (byte == -1 || byte == '\n'.code) break
		bytes.write(byte)
	}
	return bytes.toString(charset).removeSuffix("\r")
}
