package cz.pizavo.omnisign.cli

import java.net.URI

/**
 * The part of a URL that names its server, `user:password@host:port`.
 *
 * It stands in for [URI.getHost] and [URI.getPort], which know no host whose name has an underscore,
 * as names in company networks and in Docker Compose do.
 *
 * @property host The host: a name, or an IP address without brackets, spelled as in the URL.
 * @property port The port, or `null` when the URL names none.
 * @property userInfo The username and the password as the URL writes them, or `null` for none.
 */
internal data class UrlAuthority(val host: String, val port: Int?, val userInfo: String?) {

	companion object {
		/** The ports a server can listen on. */
		private val PORTS = 1..65535

		/** Everything up to the last `@`, the host, which is in brackets when it has a `:`, and the port. */
		private val AUTHORITY = Regex("(?:(.*)@)?(?:\\[([^\\[\\]]*:[^\\[\\]]*)]|([^\\[\\]:@]+))(?::(\\d*))?")

		/** The authority of [uri], or `null` when it has none that [parse] reads. */
		fun of(uri: URI): UrlAuthority? = parse(uri.rawAuthority.orEmpty())

		/** The authority [text] writes, or `null` when it names no host or its port is not one of [PORTS]. */
		fun parse(text: String): UrlAuthority? {
			val groups = AUTHORITY.matchEntire(text)?.groups ?: return null
			val port = groups[4]?.value?.takeIf { it.isNotEmpty() }?.let { digits ->
				digits.toIntOrNull()?.takeIf { it in PORTS } ?: return null
			}
			return (groups[2] ?: groups[3])?.let { host -> UrlAuthority(host.value, port, groups[1]?.value) }
		}
	}
}
