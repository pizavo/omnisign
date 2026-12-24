package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.impl.DefaultClientConnectionReuseStrategy
import org.apache.hc.core5.http.HttpHeaders
import org.apache.hc.core5.http.HttpRequest
import org.apache.hc.core5.http.HttpResponse
import org.apache.hc.core5.http.HttpStatus
import org.apache.hc.core5.http.Method
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * Decides whether a connection takes another message, as HttpClient does, except that a login answers the
 * `407` to a `CONNECT` on a new connection.
 *
 * Some proxies close the connection after they have asked for the login, without saying so. A login sent
 * on it gets no answer, and a proxy that read it all the same would count it. It cannot be sent again,
 * then, as a few failed logons lock an account. On a new connection it gets its answer the first time.
 *
 * A `407` to a `CONNECT` that carried a login is left to HttpClient: an exchange that takes several
 * messages, as that of `NTLM` does, belongs to one connection.
 */
class ProxyConnectionReuseStrategy : DefaultClientConnectionReuseStrategy() {

	override fun keepAlive(request: HttpRequest, response: HttpResponse, context: HttpContext?): Boolean {
		val asksForLogin = Method.CONNECT.isSame(request.method) &&
				response.code == HttpStatus.SC_PROXY_AUTHENTICATION_REQUIRED &&
				!request.containsHeader(HttpHeaders.PROXY_AUTHORIZATION)
		return !asksForLogin && super.keepAlive(request, response, context)
	}
}
