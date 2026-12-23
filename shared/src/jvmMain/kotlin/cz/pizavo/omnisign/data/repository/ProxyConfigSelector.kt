package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * A [ProxySelector] that names the proxy [config] sets for a URL, as a [CommonsDataLoader] given
 * [config] would take it: the proxy of the URL's scheme, `http` or `https`, unless the URL's host is
 * among the hosts that proxy excludes. A host is excluded by an entry that equals it, by `*`, and by
 * an entry `*.domain` when it ends in `.domain`, all in any case. Any other URL goes directly.
 *
 * It lets a [PublicTargetRoutePlanner] stand in for the route planner DSS builds from [config].
 *
 * @property config The proxy settings the configuration makes.
 */
class ProxyConfigSelector(private val config: ProxyConfig) : ProxySelector() {

	/** The proxy [config] sets for [uri], or [Proxy.NO_PROXY] when [uri] goes directly. */
	override fun select(uri: URI): List<Proxy> {
		val properties = when (uri.scheme?.lowercase()) {
			HTTPS -> config.httpsProperties
			HTTP -> config.httpProperties
			else -> null
		}
		val host = uri.host?.lowercase()
		if (properties == null || host == null || properties.excludedHosts.orEmpty().any { excludes(it, host) }) {
			return listOf(Proxy.NO_PROXY)
		}
		return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(properties.host, properties.port)))
	}

	/** Nothing: a proxy that cannot be reached fails the download, as with DSS's own planner. */
	override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit

	companion object {
		/** The scheme of a URL whose requests go through the `http` proxy settings. */
		private const val HTTP = "http"

		/** The scheme of a URL whose requests go through the `https` proxy settings. */
		private const val HTTPS = "https"

		/** The entry of an excluded-hosts list that excludes every host. */
		private const val EVERY_HOST = "*"

		/** The start of an excluded-hosts entry that excludes every host in a domain. */
		private const val DOMAIN_PREFIX = "*."

		/** Whether the excluded-hosts entry [entry] excludes the lower-case host name [host]. */
		private fun excludes(entry: String, host: String): Boolean {
			val pattern = entry.lowercase()
			return host == pattern || pattern == EVERY_HOST ||
				(pattern.startsWith(DOMAIN_PREFIX) && host.endsWith(pattern.removePrefix(EVERY_HOST)))
		}
	}
}
