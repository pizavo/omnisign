package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecChainHandler
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse

/**
 * The step of a request that sets the schemes a proxy's challenge is answered in: those the login
 * of the proxy on the request's route takes ([ProxyLoginAttempt.schemes]), or a proxy without one gets
 * ([proxyAuthSchemes]).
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
 * @property tunnelUp Whether the step runs once a route's tunnel is up.
 */
class ProxySchemesExec(private val tunnelUp: Boolean) : ExecChainHandler {

	override fun execute(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
	): ClassicHttpResponse {
		val context = scope.clientContext
		val proxyAnswers = scope.route.proxyHost != null && !(tunnelUp && scope.route.isTunnelled)
		context.answerProxyIn(
			if (proxyAnswers) ProxyLoginAttempt.of(context)?.schemes() ?: proxyAuthSchemes(null) else emptyList()
		)
		return chain.proceed(request, scope)
	}
}
