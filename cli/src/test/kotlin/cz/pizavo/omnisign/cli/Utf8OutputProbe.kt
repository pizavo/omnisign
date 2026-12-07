package cz.pizavo.omnisign.cli

/** Czech, an emoji and Greek, which no single-byte code page holds together, for [main] to print. */
const val UTF8_PROBE_TEXT = "Vojtěch ✅ Ελληνικά"

/**
 * Print [UTF8_PROBE_TEXT] to stdout and to stderr after [useUtf8OutsideConsoles], which the CLI's own entry point
 * calls before it prints anything, for [StandardStreamEncodingTest] to read from a JVM of its own.
 */
fun main() {
	useUtf8OutsideConsoles()
	print(UTF8_PROBE_TEXT)
	System.err.print(UTF8_PROBE_TEXT)
}
