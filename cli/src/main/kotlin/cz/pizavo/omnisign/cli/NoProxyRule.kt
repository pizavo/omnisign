package cz.pizavo.omnisign.cli

import java.net.InetAddress

/**
 * An entry of the `no_proxy` environment variable: the hosts a request reaches without the proxy the
 * environment names, as curl reads them.
 */
sealed interface NoProxyRule {

	/**
	 * Whether a request to [host] on [port] goes without the proxy.
	 *
	 * @param host The host of the request's URL, in lower case, without brackets or a final dot.
	 * @param address The address [host] writes, or `null` when it is a name.
	 * @param port The port of the request: its URL's, or the default port of its scheme.
	 */
	fun matches(host: String, address: InetAddress?, port: Int): Boolean

	/** The entry `*`: every host. */
	data object Everything : NoProxyRule {
		override fun matches(host: String, address: InetAddress?, port: Int): Boolean = true
	}

	/**
	 * A host name: that host, and every name in its domain.
	 *
	 * @property name The name, in lower case, without the dot or `*.` the entry may start with.
	 * @property port The only port it applies to, or `null` for every port.
	 */
	data class Domain(val name: String, val port: Int? = null) : NoProxyRule {
		override fun matches(host: String, address: InetAddress?, port: Int): Boolean =
			address == null && (host == name || host.endsWith(".$name")) && (this.port == null || this.port == port)
	}

	/**
	 * An IP address: that address, however the URL writes it.
	 *
	 * @property address The address.
	 * @property port The only port it applies to, or `null` for every port.
	 */
	data class Address(val address: InetAddress, val port: Int? = null) : NoProxyRule {
		override fun matches(host: String, address: InetAddress?, port: Int): Boolean =
			address == this.address && (this.port == null || this.port == port)
	}

	/**
	 * A range of IP addresses in CIDR notation, such as `10.0.0.0/8`: every address in it. A host name
	 * is not looked up to match it.
	 *
	 * @property network An address of the range.
	 * @property prefixLength How many of its leading bits every address of the range shares.
	 */
	data class Range(val network: InetAddress, val prefixLength: Int) : NoProxyRule {
		override fun matches(host: String, address: InetAddress?, port: Int): Boolean {
			val bits = address?.let(::bitsOf) ?: return false
			val networkBits = bitsOf(network)
			return bits.length == networkBits.length && bits.take(prefixLength) == networkBits.take(prefixLength)
		}

		/** The bits of [address], from the most significant on, each as `0` or `1`. */
		private fun bitsOf(address: InetAddress): String =
			address.address.joinToString("") { it.toUByte().toString(radix = 2).padStart(Byte.SIZE_BITS, '0') }
	}

	companion object {
		/** The entry that matches every host. */
		private const val EVERY_HOST = "*"

		/** A host name in lower case, without a leading or a final dot. */
		private val HOST_NAME = Regex("[a-z0-9_-]+(\\.[a-z0-9_-]+)*")

		/**
		 * The rule [entry] writes: `*`, a host name or a domain, with a leading dot or `*.` or without,
		 * or an IP address, the last two with a `:port` or without, or a range such as `10.0.0.0/8`. An
		 * IPv6 address may stand in brackets, and has to before a port.
		 *
		 * @param entry An entry of the list, without the space around it.
		 * @return The rule, or `null` when [entry] writes none.
		 */
		fun parse(entry: String): NoProxyRule? {
			val text = entry.lowercase()
			if (text == EVERY_HOST) return Everything
			if ('/' in text) return range(text)
			ipLiteral(text)?.let { return Address(it) }
			val authority = UrlAuthority.parse(text)?.takeIf { it.userInfo == null } ?: return null
			ipLiteral(authority.host)?.let { return Address(it, authority.port) }
			val name = authority.host.removePrefix("*.").removePrefix(".").removeSuffix(".")
			return Domain(name, authority.port).takeIf { HOST_NAME.matches(name) }
		}

		/** The IP address [text] writes, or `null` when it writes none. It never looks a name up. */
		fun ipLiteral(text: String): InetAddress? =
			try {
				InetAddress.ofLiteral(text)
			} catch (_: IllegalArgumentException) {
				null
			}

		/** The range `address/length` [text] writes, or `null` when it writes none. */
		private fun range(text: String): Range? {
			val network = ipLiteral(text.substringBefore('/').removeSurrounding("[", "]")) ?: return null
			val length = text.substringAfter('/').toIntOrNull() ?: return null
			return Range(network, length).takeIf { length in 0..network.address.size * Byte.SIZE_BITS }
		}
	}
}
