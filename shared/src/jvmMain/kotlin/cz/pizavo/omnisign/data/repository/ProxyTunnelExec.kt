package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecChainHandler
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpStatus

/**
 * The step of a request that lets nothing pass for the answer of an `https` server but what came out
 * of the tunnel to it.
 *
 * HttpClient asks a proxy for the tunnel with a `CONNECT`, and when the proxy answers with anything but
 * a `200`, it hands that answer up as the final one to the request itself. It came over the unencrypted
 * connection to the proxy, so the proxy wrote it, or anyone in between. The steps above cannot tell:
 * they would follow its redirect, to an `http` address too, answer its `401` with the server's password,
 * send the request again when its status asks for that, and read its body as the server's. This step ends
 * the request with a [ProxyTunnelRefusedException] instead, whatever the answer holds.
 *
 * A [ProxyAuthDataLoader] puts one at each [Position]. The one in the tunnel notes in the request's
 * context that the request came that far, which it does only once the tunnel is up, and the other two
 * begin each time without that note, as HttpClient opens another tunnel when it sends the request again.
 *
 * They go by the request's route alone, so it does not matter who planned it ([PublicTargetRoutePlanner]).
 * A request without a tunnel passes unchanged. That is one that reaches its server directly, and one for
 * an `http` server: the proxy answers that in the server's place, and nothing tells the two apart.
 *
 * @property position Where among the steps of a request this one stands.
 */
class ProxyTunnelExec(private val position: Position) : ExecChainHandler {

	/** Where a [ProxyTunnelExec] stands among the steps of a request, from the outside in. */
	enum class Position {
		/**
		 * In front of [ProxyLoginExec], where a `407` to the `CONNECT` arrives that was no verdict on the
		 * proxy's login, as when the proxy has none.
		 */
		BEFORE_LOGIN,

		/**
		 * In front of the step that connects. Every answer to the `CONNECT` ends here but a `407`, which
		 * [ProxyLoginExec] gets to judge first.
		 */
		BEFORE_CONNECT,

		/** Behind the step that connects, where only the server at the end of the tunnel answers. */
		IN_TUNNEL,
	}

	override fun execute(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
	): ClassicHttpResponse {
		val route = scope.route
		val context = scope.clientContext
		context.setAttribute(TUNNEL_REACHED, position == Position.IN_TUNNEL)
		val response = chain.proceed(request, scope)
		if (!route.isTunnelled || context.getAttribute(TUNNEL_REACHED) == true) return response
		if (position == Position.BEFORE_CONNECT && response.code == HttpStatus.SC_PROXY_AUTHENTICATION_REQUIRED) {
			return response
		}
		response.close()
		throw ProxyTunnelRefusedException(route.proxyHost, route.targetHost, response.code)
	}

	companion object {
		/** The name of the context attribute that holds whether the request came through a tunnel. */
		private const val TUNNEL_REACHED = "omnisign.proxy-tunnel"
	}
}
