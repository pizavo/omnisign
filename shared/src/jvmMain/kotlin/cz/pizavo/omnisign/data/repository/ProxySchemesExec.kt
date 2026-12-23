package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecChainHandler
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse

/**
 * The step of a request that sets the schemes a proxy's challenge is answered in: those the login
 * of the proxy on the request's route takes, or a proxy without one gets ([proxyAuthSchemes]).
 *
 * Where no proxy can have asked, it sets none. HttpClient answers a `407` whoever sends it, also one
 * from a server it reached directly or through a tunnel, and then fails with an exception no caller
 * expects, as there is no proxy to make a `Negotiate` token for, or none to send the answer to.
 *
 * A [ProxyAuthDataLoader] puts one in front of the step that connects, for the request or the
 * `CONNECT` the proxy sees, and one with [tunnelUp] set behind it, where a tunnel to an `https`
 * server is up and only that server answers. A request sent again on a new connection passes both
 * again.
 *
 * @property logins The logins of the proxies the loader may go through.
 * @property tunnelUp Whether the step runs once a route's tunnel is up.
 */
class ProxySchemesExec(
	private val logins: List<ProxyLogin>,
	private val tunnelUp: Boolean,
) : ExecChainHandler {

	override fun execute(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
	): ClassicHttpResponse {
		val asking = scope.route.proxyHost?.takeUnless { tunnelUp && scope.route.isTunnelled }
		val schemes = asking?.let { proxy ->
			proxyAuthSchemes(logins.firstOrNull { it.matches(proxy.hostName, proxy.port) })
		}
		val context = scope.clientContext
		context.requestConfig = RequestConfig.copy(context.requestConfigOrDefault)
			.setProxyPreferredAuthSchemes(schemes.orEmpty())
			.build()
		return chain.proceed(request, scope)
	}
}
