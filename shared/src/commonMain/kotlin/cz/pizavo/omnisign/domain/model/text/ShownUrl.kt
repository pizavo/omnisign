package cz.pizavo.omnisign.domain.model.text

/** What [shownUrl] writes in place of each part of a URL it leaves out. */
internal const val LEFT_OUT_OF_URL = "..."

/** The scheme a URL starts with, and the white space it may have before it. */
private val URL_START = Regex("""\s*[A-Za-z][A-Za-z0-9+.-]*://""")

/** The host of a URL, an IPv6 address in square brackets included, with its port if it names one. */
private val HOST_AND_PORT = Regex("""(\[[^\[\]\s]+\]|[^\[\]:\s]+)(:[0-9]*)?""")

/** An `@` in the path of a URL that does not start a part of it. */
private val AT_INSIDE_PART = Regex("""[^/]@""")

/**
 * [url] as it is shown to someone who must not learn the credentials it may hold: `...` stands in
 * place of the user information before its host, and of everything from its query on, where many
 * addresses carry an access key. The mark also tells that this is not the whole URL.
 * `https://user:secret@tl.example.org/list.xml?key=1` is shown as
 * `https://...@tl.example.org/list.xml?...`, and a URL that has neither part as it is written.
 *
 * Whether a query, or the fragment after it, holds a key cannot be told, so neither is ever shown.
 * Nor can it always be told where the user information ends, as when a password holds a `/`, `?` or
 * `#` that is not percent-encoded, or when the path holds a URL of its own; then only the scheme is
 * shown ([mayEndUserInfo]). That also hides a harmless URL with an `@` inside a part of its path, as
 * in `https://tl.example.org/lists@2026/list.xml`. A text that holds an `@` but does not start like a
 * URL is not shown at all.
 *
 * Three secrets cannot be recognised and are shown:
 * - one that is part of the path, as in `https://tl.example.org/key-abc/list.xml`;
 * - user information that ends in a `/`, as in `https://us/er:secret/@example.org`, since
 *   `/@lists/list.xml` is a common path;
 * - what stands before the `?` or `#` in user information that holds a `/` first, as `12/se` does in
 *   `https://user:12/se?cret@example.org`, since an `@` in a query is common.
 *
 * The last two are shown only where what stands before the first `/` reads like a host, with or
 * without a port, which is what every program takes it for.
 */
fun shownUrl(url: String): String {
	val start = URL_START.matchAt(url, 0)?.value
		?: return if ('@' in url) LEFT_OUT_OF_URL else url.withoutQuery()
	val rest = url.substring(start.length)
	val authority = rest.takeWhile { it !in "/?#" }
	val tail = rest.substring(authority.length)
	val userInfo = authority.substringBeforeLast('@', missingDelimiterValue = "")
	val host = authority.substringAfterLast('@')
	return when {
		'@' !in rest -> url.withoutQuery()
		!HOST_AND_PORT.matches(host) -> start + LEFT_OUT_OF_URL
		userInfo.isEmpty() -> if (mayEndUserInfo(tail)) start + LEFT_OUT_OF_URL else url.withoutQuery()
		'@' in tail -> start + LEFT_OUT_OF_URL
		else -> "$start$LEFT_OUT_OF_URL@$host${tail.withoutQuery()}"
	}
}

/**
 * [message] with [url] written as [shownUrl] writes it wherever the message names it, whatever the case, as
 * DSS's data loader does for every request it could not complete.
 *
 * Where [shownUrl] cannot tell what in [url] is secret and shows its scheme alone, the message ends with it: the
 * reason DSS writes after the URL may name the host the request went to, which is then a part of the user
 * information.
 */
fun withShownUrl(message: String, url: String): String {
	val shown = shownUrl(url)
	return when {
		shown == url -> message
		shown.substringAfter("://") == LEFT_OUT_OF_URL && message.contains(url, ignoreCase = true) ->
			message.take(message.indexOf(url, ignoreCase = true)) + shown
		else -> message.replace(url, shown, ignoreCase = true)
	}
}

/**
 * Whether an `@` in [tail], which follows what reads like the host of a URL without user information,
 * may end user information after all, whose password holds a `/`, `?` or `#`.
 *
 * In the path, only an `@` directly after a `/` is taken for harmless, as in `/@lists/list.xml`. One in
 * the query or the fragment is harmless after a path, but not directly after the host, nor after a
 * path that holds a URL of its own.
 */
private fun mayEndUserInfo(tail: String): Boolean {
	val path = tail.takeWhile { it !in "?#" }
	return AT_INSIDE_PART.containsMatchIn(path) || ('@' in tail && (path.isEmpty() || "://" in path))
}

/**
 * This text with everything after its first `?` or `#` replaced by `...`, or as it is when nothing
 * follows them.
 */
private fun String.withoutQuery(): String {
	val end = indexOfFirst { it == '?' || it == '#' } + 1
	return if (end == 0 || end == length) this else take(end) + LEFT_OUT_OF_URL
}
