package cz.pizavo.omnisign.ui.platform

/**
 * An absolute `http` or `https` URL with a host name or an IPv4 address, an optional port and, after a `/`, `?` or
 * `#`, printable ASCII. The scheme's letters are spelled out in both cases rather than matched without regard to case,
 * because Kotlin's case-insensitive matching on the JVM folds letters outside ASCII too, so that `ſ` matches `s`.
 */
private val WebUrlPattern = Regex("""[hH][tT][tT][pP][sS]?://[A-Za-z0-9.-]+(:[0-9]{1,5})?([/?#][\x21-\x7E]*)?""")

/**
 * Whether [url] is a web address the app may open: an absolute `http` or `https` URL whose host is a host name or an
 * IPv4 address, with an optional port, and which holds nothing but printable ASCII.
 *
 * Any other URL is refused, the kinds that do harm among them: a `javascript:` URL, whose script runs in the page
 * that opens it; a `data:` URL, which carries a page of its own; a `file:` URL or one whose scheme starts another
 * program, such as `ms-msdt:`; a URL with user information, such as `https://example.org@another.example/`, which
 * names one host and opens another; and a URL with white space, control characters or characters outside ASCII,
 * which a browser drops or reads otherwise than the link shows them.
 *
 * @param url The URL a link would open.
 * @return `true` when [url] is such a web address.
 */
fun isWebUrl(url: String): Boolean = WebUrlPattern.matches(url)
