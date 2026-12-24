package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpStatus
import org.apache.hc.core5.http.Method
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor
import org.apache.hc.core5.http.io.HttpClientConnection
import org.apache.hc.core5.http.io.HttpResponseInformationCallback
import org.apache.hc.core5.http.protocol.HttpContext
import org.apache.hc.core5.io.CloseMode
import org.apache.hc.core5.util.Timeout

/**
 * Lets a tunnel begin only when the proxy has sent nothing behind the `200` that opens it.
 *
 * TLS begins with the client's message, so what arrives before that comes from no server at the end of
 * the tunnel, but from the proxy or from anyone on the unencrypted way to it. HttpCore keeps what it has
 * read of it when the connection turns to TLS, and would take it for the server's answer, however
 * genuine the server's certificate is. This executor closes such a connection instead and ends the
 * request with a [ProxyForgedAnswerException]. What arrives later is read by the TLS handshake, which
 * fails on it.
 *
 * An ordinary proxy sends nothing there, which takes a millisecond to find out.
 *
 * It also notes in the request's [ProxyTunnelAttempt] when the proxy is asked for the tunnel and when it
 * has opened it, so that [ProxyConnectExec] can tell whose failure a broken connection is. The `200`
 * opens the tunnel, so a connection that breaks while this executor looks behind it may be the server's
 * doing as well.
 *
 * @property next Puts each message on the wire and reads the answer.
 */
class ProxyTunnelRequestExecutor(private val next: HttpRequestExecutor) : HttpRequestExecutor() {

	override fun execute(
		request: ClassicHttpRequest,
		conn: HttpClientConnection,
		informationCallback: HttpResponseInformationCallback?,
		localContext: HttpContext,
	): ClassicHttpResponse {
		if (!Method.CONNECT.isSame(request.method)) {
			return next.execute(request, conn, informationCallback, localContext)
		}
		val tunnel = ProxyTunnelAttempt.of(localContext)
		tunnel.asked()
		val response = next.execute(request, conn, informationCallback, localContext)
		if (response.code != HttpStatus.SC_OK) return response
		tunnel.opened()
		if (!conn.isDataAvailable(Timeout.ONE_MILLISECOND)) return response
		conn.close(CloseMode.IMMEDIATE)
		throw ProxyForgedAnswerException(tunnel)
	}
}
