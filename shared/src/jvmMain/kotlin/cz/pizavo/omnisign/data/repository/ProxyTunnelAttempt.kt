package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * One request's attempt to get a tunnel to the `https` server [target] from [proxy]. [ProxyConnectExec]
 * puts it into the request's context, where [ProxyTunnelRequestExecutor] finds it: HttpClient itself puts
 * the route there only once the tunnel is up.
 *
 * @property proxy The proxy that is asked for the tunnel.
 * @property target The server the tunnel is to lead to.
 */
class ProxyTunnelAttempt(val proxy: HttpHost, val target: HttpHost) {

	companion object {
		/** The name of the context attribute that holds the attempt. */
		const val ATTRIBUTE = "omnisign.proxy-tunnel-attempt"

		/** The attempt a `CONNECT` in [context] belongs to. Every one belongs to an attempt. */
		fun of(context: HttpContext): ProxyTunnelAttempt = context.getAttribute(ATTRIBUTE) as ProxyTunnelAttempt
	}
}
