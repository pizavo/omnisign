package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * One request's attempt to get a tunnel to the `https` server [target] from [proxy]. [ProxyConnectExec]
 * puts it into the request's context, where [ProxyTunnelRequestExecutor] finds it: HttpClient itself puts
 * the route there only once the tunnel is up. The executor notes in it how far the proxy has come.
 *
 * @property proxy The proxy that is asked for the tunnel.
 * @property target The server the tunnel is to lead to.
 */
class ProxyTunnelAttempt(val proxy: HttpHost, val target: HttpHost) {

	/**
	 * Whether the proxy has been asked for the tunnel and has not opened it. Until it does, whatever goes
	 * wrong with the connection is the proxy's failure, as nothing has reached the server yet. The thread
	 * that gives up on an issuer download reads it too ([AiaDataLoader]).
	 */
	@Volatile
	var isPending: Boolean = false
		private set

	/**
	 * Whether the proxy has opened the tunnel. While neither this nor [isPending] holds, the proxy has not even
	 * been asked, because no connection to it has come about yet ([OutboundHttpCall]).
	 */
	@Volatile
	var isOpen: Boolean = false
		private set

	/** Note that the proxy is asked for the tunnel, for the first time or again with a login. */
	fun asked() {
		isPending = true
	}

	/** Note that the proxy has opened the tunnel. */
	fun opened() {
		isOpen = true
		isPending = false
	}

	companion object {
		/** The name of the context attribute that holds the attempt. */
		const val ATTRIBUTE = "omnisign.proxy-tunnel-attempt"

		/** The attempt a `CONNECT` in [context] belongs to. Every one belongs to an attempt. */
		fun of(context: HttpContext): ProxyTunnelAttempt = context.getAttribute(ATTRIBUTE) as ProxyTunnelAttempt
	}
}
