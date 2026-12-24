package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecChainHandler
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * The step of a request that says when it was the proxy that failed: when no connection to it came about,
 * and when it gave no proper answer to the `CONNECT` for a tunnel.
 *
 * HttpClient reports a proxy it cannot connect to with the same exceptions as a server, and DSS puts the
 * server's URL in front of them, so an error would blame the server, which was never asked. Behind this
 * step, only the proxy is ever connected to where the route has one, and it looks up no other host. An
 * exception that means no connection therefore becomes a [ProxyUnreachableException] there.
 *
 * For a request that needs a tunnel, it notes in the request's context which proxy is asked for one to
 * which server ([ProxyTunnelAttempt]). Until the proxy opens it, nothing has reached the server, so any
 * other failure of the connection becomes a [ProxyNoAnswerException]. HttpClient does not send the
 * request again after one, and the proxy's login with it.
 *
 * A request that was cancelled while it waited to log in keeps its own error, but one that was cancelled
 * while it waited for the proxy's answer says that the proxy did not give it in time ([AiaDataLoader]).
 *
 * A [ProxyAuthDataLoader] puts it in front of the step that connects.
 */
class ProxyConnectExec : ExecChainHandler {

	override fun execute(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
	): ClassicHttpResponse {
		val route = scope.route
		val proxy = route.proxyHost ?: return chain.proceed(request, scope)
		val tunnel = ProxyTunnelAttempt(proxy, route.targetHost)
		if (route.isTunnelled) scope.clientContext.setAttribute(ProxyTunnelAttempt.ATTRIBUTE, tunnel)
		return try {
			chain.proceed(request, scope)
		} catch (e: IOException) {
			throw when {
				e.meansNoConnection() -> ProxyUnreachableException(proxy, e)
				!tunnel.isPending || e.meansCancelled() -> e
				else -> ProxyNoAnswerException(
					tunnel, e, timedOut = e is SocketTimeoutException || scope.execRuntime.isExecutionAborted,
				)
			}
		} catch (e: HttpException) {
			throw if (tunnel.isPending) ProxyNoAnswerException(tunnel, e, timedOut = false) else e
		}
	}

	/** Whether this is how HttpClient reports that it got no connection, rather than one that broke later. */
	private fun IOException.meansNoConnection(): Boolean =
		this is ConnectException || this is NoRouteToHostException || this is UnknownHostException ||
				this is ConnectTimeoutException

	/** Whether this says that the request was cancelled before it used the connection again. */
	private fun IOException.meansCancelled(): Boolean =
		this is InterruptedIOException && this !is SocketTimeoutException
}
