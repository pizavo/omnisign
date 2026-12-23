package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHeaders
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor
import org.apache.hc.core5.http.io.HttpClientConnection
import org.apache.hc.core5.http.io.HttpResponseInformationCallback
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * Puts each message HttpClient sends on the wire, a `CONNECT` as well, and lets one that carries the
 * proxy's login leave only with the permission of the request's [ProxyLoginAttempt], which also gets
 * the answer.
 *
 * HttpClient asks for credentials once and then keeps the login: it sends it again after a broken
 * connection, after a redirect and when a tunnel has to be opened anew. All of that passes here and
 * nowhere else. Without the permission the message goes out without the login.
 *
 * A message that answers the proxy with a Kerberos ticket needs no permission. As after one with the
 * login, the proxy is answered in no other scheme from then on ([ProxyLoginAttempt.schemes]).
 */
class ProxyLoginRequestExecutor : HttpRequestExecutor() {

	override fun execute(
		request: ClassicHttpRequest,
		conn: HttpClientConnection,
		informationCallback: HttpResponseInformationCallback?,
		localContext: HttpContext,
	): ClassicHttpResponse {
		val attempt = ProxyLoginAttempt.of(localContext)
		val scheme = request.getFirstHeader(HttpHeaders.PROXY_AUTHORIZATION)?.value?.substringBefore(' ')
		if (attempt == null || scheme == null) {
			return super.execute(request, conn, informationCallback, localContext)
		}
		val carriesLogin = attempt.login.isSentIn(scheme)
		if (!carriesLogin) attempt.answerIn(scheme)
		if (carriesLogin && !attempt.send(scheme)) {
			request.removeHeaders(HttpHeaders.PROXY_AUTHORIZATION)
			return super.execute(request, conn, informationCallback, localContext)
		}
		HttpClientContext.cast(localContext).answerProxyIn(attempt.schemes())
		val response = super.execute(request, conn, informationCallback, localContext)
		if (carriesLogin) attempt.answered(response)
		return response
	}
}
