package cz.pizavo.omnisign.cli

import java.io.BufferedOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.charset.Charset

/**
 * Size of the buffer the JDK puts under `System.out` and `System.err`, which [utf8UnlessConsole] gives the streams it
 * builds too.
 */
private const val STANDARD_STREAM_BUFFER_SIZE = 128

/**
 * Make [System.out] and [System.err] write UTF-8 everywhere except to a Windows console, so that what the CLI prints,
 * the JSON of `--json` included, reaches a file or another program as UTF-8 on every system.
 *
 * The JDK writes a standard stream that goes to a Windows console in the console's code page, and any other in the
 * platform's `native.encoding`: on Windows the ANSI code page, such as windows-1250, and on Linux and macOS the
 * locale's encoding, ASCII under the C locale, each of which writes `?` for every character it lacks. A Windows console
 * keeps its code page, because it decodes what a program writes in that code page, so UTF-8 would garble every
 * character outside ASCII there. On Linux and macOS the JDK writes the locale's encoding to a terminal as well, so
 * under a locale that is not UTF-8 a terminal gets UTF-8 too.
 */
internal fun useUtf8OutsideConsoles() {
	val nativeCharset = Charset.forName(System.getProperty("native.encoding", "UTF-8"), Charsets.UTF_8)
	System.setOut(utf8UnlessConsole(System.out, FileDescriptor.out, nativeCharset))
	System.setErr(utf8UnlessConsole(System.err, FileDescriptor.err, nativeCharset))
}

/**
 * Return [stream] when it writes UTF-8 or in a Windows console's code page, and otherwise flush it and return a stream
 * that writes UTF-8 to [descriptor], buffered and flushed as the JDK's own standard streams are.
 *
 * A stream in [nativeCharset] is taken not to go to a Windows console, since the JDK writes in the console's code page
 * there. A console switched to the ANSI code page with `chcp` therefore gets UTF-8 as well.
 *
 * @param stream One of the JDK's standard streams.
 * @param descriptor The file descriptor [stream] writes to.
 * @param nativeCharset The platform's native encoding, which the JDK writes in to anything but a Windows console.
 * @return [stream] or the UTF-8 stream that replaces it.
 */
internal fun utf8UnlessConsole(stream: PrintStream, descriptor: FileDescriptor, nativeCharset: Charset): PrintStream {
	if (stream.charset() == Charsets.UTF_8 || stream.charset() != nativeCharset) return stream
	stream.flush()
	val output = BufferedOutputStream(FileOutputStream(descriptor), STANDARD_STREAM_BUFFER_SIZE)
	return PrintStream(output, true, Charsets.UTF_8)
}
