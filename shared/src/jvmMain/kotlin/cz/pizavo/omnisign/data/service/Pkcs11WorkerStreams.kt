package cz.pizavo.omnisign.data.service

import java.io.PrintStream

/**
 * Make [System.out] and [System.err] write UTF-8, the encoding in which [Pkcs11SubprocessProber] reads what a
 * PKCS#11 worker prints.
 *
 * The JDK writes a standard stream that goes to a pipe, as a worker's do, in the platform's `native.encoding`: on
 * Windows the ANSI code page, such as windows-1250, and on Linux and macOS the locale's encoding, ASCII under the C
 * locale. A token label or a module path with letters outside ASCII would then reach the parent garbled, or as `?`
 * where that encoding lacks a letter. [Pkcs11ProbeWorker] and [Pkcs11ModuleDiscoveryWorker] call this before they
 * print anything, so it holds whether the `java` command or the native launcher started them.
 *
 * Each new stream writes its UTF-8 bytes through the stream it replaces, which passes bytes on unchanged, and
 * flushes it with every line.
 */
internal fun useUtf8WorkerStreams() {
	System.setOut(PrintStream(System.out, true, Charsets.UTF_8))
	System.setErr(PrintStream(System.err, true, Charsets.UTF_8))
}
