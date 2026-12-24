package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.HttpHost

/**
 * A request failed because its proxy did not open the tunnel to the `https` server it is for, and
 * answered the `CONNECT` with [status] instead ([ProxyTunnelExec]). The message names the proxy, the
 * server and the status, and nothing else of the answer, which anyone between here and the proxy can
 * have written.
 *
 * It is an [HttpException], as [ProxyLoginRefusedException] is, because HttpClient sends a `GET` again
 * after an `IOException`, and the login to the proxy with it. Its caller gets an `IOException` all the
 * same, the one HttpClient wraps it in, with this message.
 *
 * @param proxy The proxy on the request's route.
 * @param target The server the tunnel should have led to.
 * @property status The HTTP status the proxy answered with.
 */
class ProxyTunnelRefusedException(proxy: HttpHost, target: HttpHost, val status: Int) : HttpException(
	"The proxy ${proxy.toHostString()} did not open a connection to ${target.toHostString()}, " +
			"but answered with the HTTP status $status"
)
