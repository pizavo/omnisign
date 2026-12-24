package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import java.net.ProxySelector

/**
 * Sends the HTTP requests of the program that DSS has no part in, such as those to an identity provider, by the same
 * rules as the requests of DSS: each [OutboundHttpCall] sends its request through a [ProxyAuthDataLoader].
 *
 * They go through the same proxy, past it to the same hosts, with the same logins, and share the [loginGuard] that
 * withholds a login the proxy has refused. Over `https` they take an answer from nobody but the server at the end of
 * the proxy's tunnel.
 *
 * Such requests carry secrets and fetch keys, so two rules are stricter here. A request for an `http` URL never goes
 * through a proxy, which could read it and write its answer: it fails before anything is sent. And no request is sent
 * a second time, because a code or a token in it may be good for one use only.
 *
 * @param proxy The proxy the configuration sets, with its password in [HttpProxyConfig.runtimePassword], as no
 *   credential store is asked for it. Without one, each request takes the proxy [proxySelector] names.
 * @param loginGuard Withholds a login the proxy has refused, shared with the DSS loaders of the program.
 * @param proxySelector The selector that names the proxy of each request when [proxy] is `null`: the JVM's default
 *   selector as it stands when the request is sent, or a fake in specs, which must never change the default.
 */
class OutboundHttpClient(
	proxy: HttpProxyConfig?,
	private val loginGuard: ProxyLoginGuard,
	private val proxySelector: () -> ProxySelector? = ProxySelector::getDefault,
) {
	private val proxy = proxy?.let { DssServiceFactory.proxySettings(it, it.runtimePassword) }

	/** The call that sends [request], once, when it is executed. */
	fun newCall(request: OutboundHttpRequest): OutboundHttpCall =
		OutboundHttpCall(request, proxy, loginGuard, proxySelector)
}
