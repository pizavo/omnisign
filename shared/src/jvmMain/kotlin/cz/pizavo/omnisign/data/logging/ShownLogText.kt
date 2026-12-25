package cz.pizavo.omnisign.data.logging

import cz.pizavo.omnisign.domain.model.text.LEFT_OUT_OF_URL
import cz.pizavo.omnisign.domain.model.text.shownUrl

/** What stands between the scheme of a URL and the rest of it. */
private const val AFTER_SCHEME = "://"

/** Stands for the scheme of a URL, which [shownUrl] asks for and always shows. */
private const val ANY_SCHEME = "x"

/** What may stand directly after a URL in a text: a closing bracket or quotation mark, or what ends a clause. */
private const val AFTER_URL = ".,;:'\")]}>"

/** What ends the part of a URL that may name a user, unless the line ends first. */
private val AFTER_AUTHORITY = charArrayOf('/', '?', '#', '\r', '\n')

/** What HttpClient writes before the method and the target of a request it sends. */
private const val BEFORE_REQUEST = " executing "

/** A request in such a line whose target has a query, which holds the rest of the word. */
private val REQUEST_WITH_QUERY = Regex("""($BEFORE_REQUEST[A-Z]+ /[^\s?#]*[?#])\S+""")

/** What the name of a cached copy holds in place of [AFTER_SCHEME]. */
private const val AFTER_SCHEME_IN_NAME = "___"

/**
 * The name DSS gives the cached copy of a download: its URL, percent-decoded, with a `_` for every
 * character but the letters from A to Z, the digits and `_` (`DSSUtils.getNormalizedString`).
 */
private val NAME_OF_CACHED_COPY =
	Regex("""((?:https?|ftps?|ldaps?)$AFTER_SCHEME_IN_NAME)\w+""", RegexOption.IGNORE_CASE)

/**
 * [text], a line of the log with the stack trace that may follow it, as it is written: what [shownUrl]
 * leaves out of a URL is left out of every URL in it. A library writes whole URLs, and those of the
 * configuration may hold a password or an access key.
 *
 * A URL ends at white space. A bracket, a quotation mark or a punctuation mark right before that is not
 * taken for a part of it, so `[https://tl.example.org/list.xml?key=1]...` becomes
 * `[https://tl.example.org/list.xml?...]...`. Any of them further inside is, since a password may hold
 * one, so what follows a query without white space between them is left out with it. A user name or a
 * password with white space in it is recognised too, by the `@` that follows on the same line before any
 * `/`, `?` or `#`. White space inside a query is not, and what stands after it is written.
 *
 * Two texts that spell a URL in another way are shortened as well:
 * - the name of a cached copy keeps only the scheme, as in `https___...`, because it does not tell the
 *   user information, the host and the query apart;
 * - the target of a request in a line of HttpClient, as in `executing GET /list.xml?key=1`, loses its query.
 *
 * Every other text stays as it is.
 */
internal fun shownLogText(text: String): String {
	val urls = if (AFTER_SCHEME in text) withShownUrls(text) else text
	val requests = if (BEFORE_REQUEST in urls) REQUEST_WITH_QUERY.replace(urls, "$1$LEFT_OUT_OF_URL") else urls
	if (AFTER_SCHEME_IN_NAME !in requests) return requests
	return NAME_OF_CACHED_COPY.replace(requests, "$1$LEFT_OUT_OF_URL")
}

/** [text] with each URL in it as [shownUrl] shows it. The scheme before a URL is copied with the text around it. */
private fun withShownUrls(text: String): String = buildString(text.length) {
	var copied = 0
	var mark = text.indexOf(AFTER_SCHEME)
	while (mark >= 0) {
		val end = endOfUrl(text, mark + AFTER_SCHEME.length)
		append(text, copied, mark)
		append(shownUrl(ANY_SCHEME + text.substring(mark, end)).removePrefix(ANY_SCHEME))
		copied = end
		mark = text.indexOf(AFTER_SCHEME, end)
	}
	append(text, copied, text.length)
}

/**
 * Where the URL whose user information or host starts at [from], behind an [AFTER_SCHEME], ends in [text]:
 * at the white space that follows, but before the marks of [AFTER_URL] in front of it.
 *
 * A word that ends before a [AFTER_AUTHORITY] may be the start of user information with white space in it.
 * It is taken for one when an `@` follows before that, unless a mark of [AFTER_URL] closes the word.
 */
private fun endOfUrl(text: String, from: Int): Int {
	var end = endOfWord(text, from)
	if (end > from && text[end - 1] !in AFTER_URL) {
		val authorityEnd = text.indexOfAny(AFTER_AUTHORITY, from).let { if (it < 0) text.length else it }
		var at = authorityEnd - 1
		while (at >= end && text[at] != '@') at--
		if (at >= end) end = endOfWord(text, at)
	}
	while (text[end - 1] in AFTER_URL) end--
	return end
}

/** Where the first white space from [from] on stands in [text], or the end of [text]. */
private fun endOfWord(text: String, from: Int): Int {
	var end = from
	while (end < text.length && !text[end].isWhitespace()) end++
	return end
}
