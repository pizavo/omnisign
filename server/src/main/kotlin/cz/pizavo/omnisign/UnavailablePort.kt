package cz.pizavo.omnisign

import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.config.validateTlsConfig
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket

/** The ports an address can have; the system picks a free one for 0. */
private val PORTS = 0..65_535

/**
 * Say why the server cannot listen on a port its configuration names, or return `null` when it can listen on
 * all of them: `listen.port`, and `tls.port` when the server terminates TLS itself.
 *
 * Ktor runs the application module before it opens the ports, and the module brings the trust directory in line
 * with `signing.yml`, opens the sessions database and begins the background work. A server that already runs
 * from the same configuration uses all of these too, so a second one has to ask this first, before it changes
 * what the first one works with.
 *
 * Each port is closed again before the next is opened, so two equal ports are left to [validateTlsConfig], which
 * says how to tell them apart.
 *
 * @param listen The `listen` block of `server.yml`, whose host both ports are opened on.
 * @param tls The `tls` block of `server.yml`, or `null` when the server opens no TLS connector.
 * @param open Listens on an address for a moment, as the server would, and throws an [IOException] when it cannot,
 *   as [openAndClose] does.
 * @return One line that names the address, the port, the settings they come from and the reason.
 */
internal fun unavailablePort(
	listen: ListenConfig,
	tls: TlsConfig?,
	open: (InetSocketAddress) -> Unit,
): String? =
	listOfNotNull("listen.port" to listen.port, tls?.let { "tls.port" to it.port })
		.firstNotNullOfOrNull { (setting, port) ->
			whyUnavailable(listen.host, port, open)?.let { reason ->
				"cannot listen on ${addressText(listen.host, port)} (listen.host and $setting): $reason"
			}
		}

/** Why [open] cannot listen on [port] of [host], or `null` when it can. */
private fun whyUnavailable(host: String, port: Int, open: (InetSocketAddress) -> Unit): String? {
	if (port !in PORTS) return "a port is a number from ${PORTS.first} to ${PORTS.last}"
	val address = InetSocketAddress(host, port)
	if (address.isUnresolved) return "no address was found for this host"
	return try {
		open(address)
		null
	} catch (e: IOException) {
		e.message ?: e::class.simpleName
	}
}

/**
 * Listen on [address] and stop at once. As with the server's own sockets, a port that only connections closed a
 * moment ago still hold (`TIME_WAIT`) counts as free.
 */
internal fun openAndClose(address: InetSocketAddress) {
	ServerSocket().use { socket ->
		socket.reuseAddress = true
		socket.bind(address)
	}
}

/** [host] and [port] as one address, an IPv6 host in brackets, so that its colons are not read as the port's. */
private fun addressText(host: String, port: Int): String =
	if (':' in host) "[${host.removeSurrounding("[", "]")}]:$port" else "$host:$port"
