package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.StandardAuthScheme
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.ExecChainHandler
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.HttpStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * The step of a request that gives it the login of the proxy on its route and learns whether the
 * proxy took it, by putting a [ProxyLoginAttempt] into the request's context.
 *
 * A [ProxyAuthDataLoader] puts it in front of the step that sends a request again after a broken
 * connection, so that one attempt covers every try: HttpClient keeps the login for the next try, and over
 * `http` a proxy that closes the connection after its `407` takes it only then. A `CONNECT` the proxy left
 * without an answer is not tried again ([ProxyNoAnswerException]). Each redirect starts another attempt.
 * A final `407` that is a verdict on the login becomes a [ProxyLoginRefusedException]; any other answer
 * goes on to the caller.
 *
 * A proxy without a login gets no attempt. When it asks for one over `http`, the request ends with a
 * [ProxyLoginRequiredException], unless the server may have sent that answer.
 *
 * Over `http` the attempt after a redirect keeps to the scheme the proxy was answered in before, and to
 * `Basic` only when it was answered in no other. The proxy may let the request through without a login,
 * because the connection has one or because it remembers the client, so that the server's own `407` could
 * ask for the password in `Basic` there ([ProxyLoginAttempt.schemes]).
 *
 * A request for the address of one of the proxies starts without the logins HttpClient has kept. It
 * keeps them by address, so that after a redirect there it would send the proxy's login to the server at
 * that address as well, in `Authorization` and without the guard's permission.
 *
 * @property logins The logins of the proxies the loader may go through.
 * @property guard The guard every loader of the program shares.
 * @property documentNamesServer Whether a document names the server of each request. Such a server can
 *   answer `407` itself where no tunnel leads to it, so over `http`; a `CONNECT` is answered by the
 *   proxy alone.
 */
class ProxyLoginExec(
	private val logins: List<ProxyLogin>,
	private val guard: ProxyLoginGuard,
	private val documentNamesServer: Boolean = false,
) : ExecChainHandler {

	/**
	 * The scheme the proxy of each login was answered in by the requests it let through: the first that is not
	 * `Basic`, which shows the password, or `Basic` when there is no other. It covers one request and its
	 * redirects, as every request gets a client, and with it a step, of its own.
	 */
	private val answeredIn = ConcurrentHashMap<ProxyLogin, String>()

	override fun execute(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
	): ClassicHttpResponse {
		val route = scope.route
		if (loginAt(route.targetHost) != null) scope.clientContext.forgetLogins()
		val proxy = route.proxyHost ?: return chain.proceed(request, scope)
		val login = loginAt(proxy) ?: return proceedWithoutLogin(request, scope, chain, proxy)
		val attempt = ProxyLoginAttempt(
			login = login,
			guard = guard,
			mayBeRelayed = documentNamesServer && !route.isTunnelled,
			isForProxyItself = login.matches(route.targetHost.hostName, route.targetHost.port),
			answeredIn = answeredIn[login].takeUnless { route.isTunnelled },
			isAborted = scope.execRuntime::isExecutionAborted,
		)
		scope.clientContext.setAttribute(ProxyLoginAttempt.ATTRIBUTE, attempt)
		try {
			val response = chain.proceed(request, scope)
			if (response.code != HttpStatus.SC_PROXY_AUTHENTICATION_REQUIRED) {
				attempt.answeredIn?.let { scheme ->
					answeredIn.merge(login, scheme) { before, now ->
						if (before.equals(StandardAuthScheme.BASIC, ignoreCase = true)) now else before
					}
				}
				return response
			}
			val refusal = attempt.refusal() ?: return response
			response.close()
			throw refusal
		} finally {
			attempt.close()
			scope.clientContext.removeAttribute(ProxyLoginAttempt.ATTRIBUTE)
		}
	}

	/**
	 * Send [request] through [proxy], for which there is no login. Kerberos may still have answered it.
	 *
	 * @throws ProxyLoginRequiredException When the final answer is the proxy's `407`. The one to a `CONNECT` is
	 *   up to [ProxyTunnelExec].
	 */
	private fun proceedWithoutLogin(
		request: ClassicHttpRequest,
		scope: ExecChain.Scope,
		chain: ExecChain,
		proxy: HttpHost,
	): ClassicHttpResponse {
		val response = chain.proceed(request, scope)
		val asksForLogin = response.code == HttpStatus.SC_PROXY_AUTHENTICATION_REQUIRED
		if (!asksForLogin || scope.route.isTunnelled || documentNamesServer) return response
		response.close()
		throw ProxyLoginRequiredException(proxy)
	}

	/** The login of the proxy at [host], or `null` when no proxy with a login is there. */
	private fun loginAt(host: HttpHost): ProxyLogin? = logins.firstOrNull { it.matches(host.hostName, host.port) }

	/** Drop every login HttpClient keeps in this context: those in use and those cached for later. */
	private fun HttpClientContext.forgetLogins() {
		authExchanges.clear()
		authCache?.clear()
	}
}
