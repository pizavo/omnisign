package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.SystemDefaultDnsResolver
import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.protocol.HttpContext
import java.net.ProxySelector
import java.net.UnknownHostException

/**
 * The route planner of an [AiaDataLoader] that may not reach internal addresses. It sends each
 * download where the other DSS loaders send theirs, through the proxy [proxySelector] names for it or
 * directly, and holds a download that goes through a proxy to the rule [PublicAddressDnsResolver]
 * holds a direct one to.
 *
 * A direct download connects to the target host, whose addresses the connection manager's
 * [PublicAddressDnsResolver] filters. A download through a proxy connects to the proxy alone, which
 * resolves the target itself, so that filter would judge the proxy's address, often an internal one,
 * and never the target's. For such a download the planner therefore:
 * - refuses the target with an [UnknownHostException], before anything is sent, unless its host is
 *   written so that every program reads it alike ([isPlainHost]). `012.0.0.1` is 12.0.0.1 to Java and
 *   10.0.0.1 to a proxy that reads the first part as an octal number;
 * - resolves the target's host through [resolver] and refuses it as well when any of its addresses is
 *   not public, or it has none. A direct download picks a public address itself, while a proxy may
 *   take whichever it likes;
 * - hands the connection manager the proxy with its address already resolved, through [resolver]
 *   unfiltered, so that a proxy on an internal address is still reached. The proxy is the one the
 *   operator set, never one a document names.
 *
 * What stays open is that the proxy resolves the name itself, later and perhaps with another DNS
 * server. A name whose answers change between the two lookups, or that the proxy's DNS answers with
 * an internal address and OmniSign's does not, can still lead it to one; there the proxy's own rules
 * are the last guard.
 *
 * @param proxySelector The selector that names the proxies, or `null` for the JVM's default selector
 *   as it stands when each download is planned.
 * @property resolver Resolves host names without filtering them: the target's, whose addresses the
 *   planner then judges, and the proxy's.
 */
class PublicTargetRoutePlanner(
	proxySelector: ProxySelector? = null,
	private val resolver: DnsResolver = SystemDefaultDnsResolver.INSTANCE,
) : SystemDefaultRoutePlanner(proxySelector) {

	/**
	 * The proxy a download from [target] goes through, its address resolved, or `null` when the
	 * download connects directly.
	 *
	 * @throws UnknownHostException When the download goes through a proxy and [target] is refused (see
	 *   [requirePublic]), or the proxy's host cannot be resolved.
	 */
	override fun determineProxy(target: HttpHost, context: HttpContext?): HttpHost? {
		val proxy = super.determineProxy(target, context) ?: return null
		requirePublic(target.hostName)
		val address = proxy.address ?: resolver.resolve(proxy.hostName)?.firstOrNull()
			?: throw UnknownHostException("The proxy ${proxy.hostName} cannot be resolved")
		return HttpHost(proxy.schemeName, address, proxy.hostName, proxy.port)
	}

	/**
	 * Refuse [host], the target of a download through a proxy, unless the proxy is bound to read it as
	 * OmniSign does and every address it has is public.
	 *
	 * @throws UnknownHostException When [host] is written in a form that programs read differently, or
	 *   has no address, or has one that is not public.
	 */
	private fun requirePublic(host: String) {
		if (!isPlainHost(host.removeSurrounding("[", "]"))) {
			throw UnknownHostException(
				"$host is not written in the usual form, so a proxy could take it for another host"
			)
		}
		val addresses = resolver.resolve(host).orEmpty()
		if (addresses.isEmpty()) throw UnknownHostException("$host has no address")
		if (!addresses.all { PublicAddressDnsResolver.isPublic(it) }) {
			throw UnknownHostException(
				"$host has an internal address, and downloads from internal addresses are not allowed"
			)
		}
	}

	companion object {
		/** A number from 0 to 255 without a leading zero. */
		private const val OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"

		/** An IPv4 address in its usual form: four decimal numbers without leading zeros. */
		private const val IPV4 = "$OCTET(?:\\.$OCTET){3}"

		private val PLAIN_IPV4 = Regex(IPV4)

		/** An IPv6 address: hexadecimal digits and colons, and at most an IPv4 address in its usual form at the end. */
		private val PLAIN_IPV6 = Regex("[0-9A-Fa-f:]*:(?:[0-9A-Fa-f]*|$IPV4)")

		/** The characters of a host name. Anything else, such as `%`, a program may decode or cut the name at. */
		private val NAME = Regex("[A-Za-z0-9._-]+")

		/**
		 * A name whose last label is a decimal, octal or hexadecimal number, with or without a dot
		 * after it. No domain ends in one, and programs that accept the old spellings of an IPv4 address,
		 * such as `0x7f.1`, `127.1`, `2130706433` or `127.0.0.1.`, read it as an address.
		 */
		private val NUMBER_AT_THE_END = Regex("(?:.*\\.)?(?:[0-9]+|0[xX][0-9A-Fa-f]*)\\.?")

		/**
		 * Whether every program reads [host], an IPv6 address without its brackets, as the same host: it
		 * is an IP address in its usual form, or a name that no program takes for an address.
		 */
		private fun isPlainHost(host: String): Boolean = when {
			':' in host -> PLAIN_IPV6.matches(host)
			NUMBER_AT_THE_END.matches(host) -> PLAIN_IPV4.matches(host)
			else -> NAME.matches(host)
		}
	}
}
