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
 * @property next Puts each message on the wire and reads the answer.
 */
class ProxyTunnelRequestExecutor(private val next: HttpRequestExecutor) : HttpRequestExecutor() {

	override fun execute(
		request: ClassicHttpRequest,
		conn: HttpClientConnection,
		informationCallback: HttpResponseInformationCallback?,
		localContext: HttpContext,
	): ClassicHttpResponse {
		val response = next.execute(request, conn, informationCallback, localContext)
		if (!Method.CONNECT.isSame(request.method) || response.code != HttpStatus.SC_OK) return response
		if (conn.isDataAvailable(Timeout.ONE_MILLISECOND)) {
			conn.close(CloseMode.IMMEDIATE)
			throw ProxyForgedAnswerException(ProxyTunnelAttempt.of(localContext))
		}
		return response
	}
}
