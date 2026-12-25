package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.text.shownInReport

/**
 * The [text] of a library or a driver as the terminal shows it: each line written with [shownInReport], save its tabs.
 * It may have several lines and may repeat a name that a document, a certificate or a token gives, whose control
 * characters would otherwise reach the terminal.
 */
internal fun shownLines(text: String): String = text.lineSequence().joinToString("\n") { line ->
	line.split('\t').joinToString("\t", transform = ::shownInReport)
}
