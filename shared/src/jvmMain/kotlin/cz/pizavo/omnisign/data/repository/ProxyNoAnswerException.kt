package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpException

/**
 * A request failed because its proxy gave no proper answer to the `CONNECT` for the tunnel to the `https`
 * server ([ProxyConnectExec]): it stayed silent, closed the connection, or sent something that is no HTTP
 * or breaks off. The server was never asked. The message names the proxy and the server, and nothing of
 * what the proxy sent, which [cause] may quote.
 *
 * It is an [HttpException] for the reason [ProxyTunnelRefusedException] is one.
 *
 * @param tunnel The attempt to get the tunnel, which names the proxy and the server.
 * @param cause What HttpClient made of it.
 * @param timedOut Whether the proxy left the request waiting, rather than breaking off.
 */
class ProxyNoAnswerException(tunnel: ProxyTunnelAttempt, cause: Exception, timedOut: Boolean) : HttpException(
	"The proxy ${tunnel.proxy.toHostString()} ${if (timedOut) "did not answer in time" else "gave no valid answer"} " +
			"when it was asked for a connection to ${tunnel.target.toHostString()}",
	cause,
)
