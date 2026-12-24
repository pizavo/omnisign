package cz.pizavo.omnisign.ui.platform

/**
 * An absolute `http` or `https` URL with a host, an optional port and, after a `/`, `?` or `#`, printable ASCII. Its
 * groups are the host and the port, the second empty when there is none. The scheme's letters are spelled out in both
 * cases rather than matched without regard to case, because Kotlin's case-insensitive matching on the JVM folds
 * letters outside ASCII too, so that `ſ` matches `s`.
 */
private val WebUrlPattern =
    Regex("""[hH][tT][tT][pP][sS]?://([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?(?:[/?#][\x21-\x7E]*)?""")

/** The highest port there is. */
private const val HighestPort = 65_535

/** The last label of a host that a browser takes for an IPv4 address: a decimal or a hexadecimal number. */
private val NumericLabel = Regex("""[0-9]+|0[xX][0-9A-Fa-f]*""")

/** A number from 0 to 255 without leading zeros, as a part of [Ipv4Address]. */
private const val Ipv4Part = """(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"""

/** An IPv4 address in the one form that every program reads alike: four decimal numbers. */
private val Ipv4Address = Regex("""(?:$Ipv4Part\.){3}$Ipv4Part""")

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
 * So is a URL no browser opens, with a port above 65535 or with a host that ends in a number and is no IPv4 address,
 * such as `256.1.1.1`: the URL standard takes every host that ends in a number for one. It also reads addresses in
 * other forms, `192.168.010.1` as `192.168.8.1` and `127.1` as `127.0.0.1`. Those are refused too, since the browser
 * would open another address than the link shows.
 *
 * @param url The URL a link would open.
 * @return `true` when [url] is such a web address.
 */
fun isWebUrl(url: String): Boolean {
    val (host, port) = WebUrlPattern.matchEntire(url)?.destructured ?: return false
    if (port.isNotEmpty() && port.toInt() > HighestPort) return false
    val endsInNumber = NumericLabel.matches(host.removeSuffix(".").substringAfterLast('.'))
    return !endsInNumber || Ipv4Address.matches(host)
}
