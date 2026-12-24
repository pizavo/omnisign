package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpException

/**
 * A request failed because its proxy opened the tunnel to the `https` server and sent something of its
 * own through it, before the encrypted connection to the server had begun
 * ([ProxyTunnelRequestExecutor]). The message names the proxy and the server, and nothing of what the
 * proxy sent.
 *
 * It is an [HttpException] for the reason [ProxyTunnelRefusedException] is one.
 *
 * @param tunnel The attempt to get the tunnel, which names the proxy and the server.
 */
class ProxyForgedAnswerException(tunnel: ProxyTunnelAttempt) : HttpException(
	"The proxy ${tunnel.proxy.toHostString()} answered in the place of ${tunnel.target.toHostString()}, " +
			"before the encrypted connection to it began"
)
