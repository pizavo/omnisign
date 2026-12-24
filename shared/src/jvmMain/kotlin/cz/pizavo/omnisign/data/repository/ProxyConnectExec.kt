package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecChainHandler
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/**
 * The step of a request that says when it was the proxy that no connection came about to.
 *
 * HttpClient reports a proxy it cannot connect to with the same exceptions as a server, and DSS puts the
 * server's URL in front of them, so an error would blame the server, which was never asked. Behind this
 * step, only the proxy is ever connected to where the route has one, and it looks up no other host. An
 * exception that means no connection therefore becomes a [ProxyUnreachableException] there.
 *
 * A [ProxyAuthDataLoader] puts it in front of the step that connects.
 */
class ProxyConnectExec : ExecChainHandler {

	override fun execute(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
	): ClassicHttpResponse {
		val proxy = scope.route.proxyHost ?: return chain.proceed(request, scope)
		return try {
			chain.proceed(request, scope)
		} catch (e: IOException) {
			throw if (e.meansNoConnection()) ProxyUnreachableException(proxy, e) else e
		}
	}

	/** Whether this is how HttpClient reports that it got no connection, rather than one that broke later. */
	private fun IOException.meansNoConnection(): Boolean =
		this is ConnectException || this is NoRouteToHostException || this is UnknownHostException ||
				this is ConnectTimeoutException
}
