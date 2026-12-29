package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.ChainElement
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder
import java.net.ProxySelector
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A DSS [CommonsDataLoader] whose client answers a proxy's challenge in whichever of `NTLM`,
 * `Digest`, `Basic` and `Negotiate` the proxy offers. DSS's own loader answers `Basic` and `Digest`
 * alone, so a proxy that takes only a Windows login refused it.
 *
 * The proxy the configuration sets ([getProxyConfig]) is sent its username and password
 * ([ProxyLogin]). Without one, the loader goes through the proxy [proxySelector] names, and sends it
 * a login only when that selector knows one ([ProxyLoginSource]). `Negotiate` needs neither and
 * uses the operating system's Kerberos login ([ProxySpnegoScheme]). It comes last for a proxy that
 * has a login, and is all that a proxy without one gets ([proxyAuthSchemes]).
 *
 * The servers the loader requests from, such as a timestamp server, get the credentials DSS keeps
 * for them, in the schemes DSS uses ([SERVER_AUTH_SCHEMES]). None of them can ask for `Negotiate`,
 * `NTLM` or a proxy's login, not even with a `407` that only a proxy should send, except where a proxy
 * passes such an answer on over `http`, which looks like the proxy's own ([ProxySchemesExec]).
 *
 * A message that carries the proxy's login leaves only with the permission of the [loginGuard]
 * ([ProxyLoginRequestExecutor]). A login the proxy has refused is withheld from the requests that
 * follow, which then fail with a [ProxyLoginRefusedException] unless the proxy lets them through
 * without it ([ProxyLoginExec], [ProxyLoginGuard]). When the proxy cannot be reached, or gives no proper
 * answer to the request for a tunnel, the error says that it was the proxy ([ProxyConnectExec]). A login
 * that opens a tunnel goes out on a connection of its own ([ProxyConnectionReuseStrategy]).
 *
 * Over `https` only the server at the end of the proxy's tunnel can answer a request. When the proxy
 * opens none, the request fails with a [ProxyTunnelRefusedException], whatever the proxy answered
 * ([ProxyTunnelExec]), and with a [ProxyForgedAnswerException] when the proxy opens one and sends an
 * answer of its own through it ([ProxyTunnelRequestExecutor]). Nor does the loader follow a redirect
 * from `https` to `http` ([HttpsKeepingRedirectStrategy]), unless [followsToHttp] says that its
 * downloads need no protection on their way.
 *
 * A server cannot hold up an operation with an answer that only asks for more requests: the loader makes
 * a pause of at most [LONGEST_RETRY_PAUSE] before a second try ([ShortRetryStrategy]), and never one
 * longer than its own timeout, and follows at most [MAX_REDIRECTS] redirects. DSS's own limit on the time of a
 * whole request is off. DSS keeps it with threads that every loader would start for itself and never end, and it
 * would cut off a long download within the limits OmniSign sets.
 *
 * It downloads over `http` and `https` alone, as DSS's loader does by default. One that also reads `ldap`,
 * `ftp` or `file` URLs names them in [setAcceptedProtocols].
 *
 * Every DSS loader [DssServiceFactory] and [TrustedSourceRegistry] build is one, with the content
 * type of the request it sends: [OCSP_REQUEST] for OCSP, [TIMESTAMP_QUERY] for a timestamp server,
 * and none for downloads.
 *
 * @param contentType The content type of the body the loader posts, or `null` when it only downloads.
 * @property kerberos Where `Negotiate` gets its Kerberos login and its GSS-API: the operating
 *   system's, or fakes in specs, which must never use the machine's real login.
 * @property proxySelector The selector that names the proxy of each request when the configuration
 *   sets none: the JVM's default selector as it stands when the client is built, or a fake in specs,
 *   which must never change the default.
 * @property loginGuard Withholds a login the proxy has refused. Every loader of the program gets the same
 *   one from [DssServiceFactory] and [TrustedSourceRegistry].
 * @property documentNamesServer Whether the URLs the loader requests come from a document, so that a
 *   `407` over `http` may be the answer of a server its author chose ([ProxyLoginGuard.doubted]).
 * @property followsToHttp Whether the loader follows a redirect from `https` to `http`, as it may for
 *   issuer certificates and revocation data, which are signed and mostly served over `http` anyway. A
 *   timestamp request may carry a password, and `https` alone protects a trusted list that is
 *   configured without a signing certificate.
 */
open class ProxyAuthDataLoader(
	contentType: String? = null,
	private val kerberos: ProxyKerberos = ProxyKerberos(),
	internal val proxySelector: () -> ProxySelector? = ProxySelector::getDefault,
	private val loginGuard: ProxyLoginGuard = ProxyLoginGuard(),
	private val documentNamesServer: Boolean = false,
	private val followsToHttp: Boolean = false,
) : CommonsDataLoader(contentType) {

	init {
		targetPreferredAuthSchemes = SERVER_AUTH_SCHEMES
		timeoutRequest = 0
	}

	/**
	 * Download [url], even when its scheme, `http` or `https`, is written in capital letters or a blank stands
	 * before or after it, as in certificates and configurations. DSS takes only an address that begins with the
	 * scheme in small letters.
	 */
	override fun get(url: String): ByteArray {
		val address = url.trim { it <= ' ' }
		val scheme = HTTP_SCHEME.find(address)?.value ?: return super.get(url)
		return super.get(scheme.lowercase() + address.removePrefix(scheme))
	}

	override fun getHttpClientBuilder(url: String): HttpClientBuilder {
		val selector = proxySelector()
		return super.getHttpClientBuilder(url)
			.apply { if (!followsToHttp) setRedirectStrategy(HttpsKeepingRedirectStrategy()) }
			.setProxySelector(selector)
			.setDefaultAuthSchemeRegistry(proxyAuthSchemeRegistry(kerberos))
			.setDefaultCredentialsProvider(ProxyCredentialsProvider(credentialsProvider))
			.setRequestExecutor(ProxyTunnelRequestExecutor(ProxyLoginRequestExecutor()))
			.setConnectionReuseStrategy(ProxyConnectionReuseStrategy())
			.setRetryStrategy(ShortRetryStrategy(minOf(LONGEST_RETRY_PAUSE, timeoutResponse.milliseconds)))
			.addExecInterceptorBefore(
				ChainElement.RETRY.name, "tunnel-login", ProxyTunnelExec(ProxyTunnelExec.Position.BEFORE_LOGIN)
			)
			.addExecInterceptorBefore(
				ChainElement.RETRY.name,
				"proxy-login",
				ProxyLoginExec(proxyLogins(selector), loginGuard, documentNamesServer),
			)
			.addExecInterceptorBefore(
				ChainElement.CONNECT.name, "proxy-schemes", ProxySchemesExec(tunnelUp = false)
			)
			.addExecInterceptorBefore(
				ChainElement.MAIN_TRANSPORT.name, "tunnel-schemes", ProxySchemesExec(tunnelUp = true)
			)
			.addExecInterceptorBefore(
				ChainElement.CONNECT.name, "tunnel-answer", ProxyTunnelExec(ProxyTunnelExec.Position.BEFORE_CONNECT)
			)
			.addExecInterceptorBefore(ChainElement.CONNECT.name, "proxy-connection", ProxyConnectExec())
			.addExecInterceptorBefore(
				ChainElement.MAIN_TRANSPORT.name, "tunnel-up", ProxyTunnelExec(ProxyTunnelExec.Position.IN_TUNNEL)
			)
	}

	/** The request settings of DSS's loader, with at most [MAX_REDIRECTS] redirects for one request. */
	override fun getRequestConfigBuilder(): RequestConfig.Builder =
		super.getRequestConfigBuilder().setMaxRedirects(MAX_REDIRECTS)

	/**
	 * The logins of the proxies the loader goes through: those of the proxies the configuration sets
	 * that have a username and a password or, when it sets none, those [selector] knows.
	 */
	protected fun proxyLogins(selector: ProxySelector?): List<ProxyLogin> {
		val config = proxyConfig ?: return (selector as? ProxyLoginSource)?.proxyLogins().orEmpty()
		return listOfNotNull(config.httpProperties, config.httpsProperties).mapNotNull { it.login() }.distinct()
	}

	companion object {
		/** The content type of an OCSP request, as DSS's own OCSP loader sends it. */
		const val OCSP_REQUEST = "application/ocsp-request"

		/** The content type of a timestamp request, as DSS's own timestamp loader sends it. */
		const val TIMESTAMP_QUERY = "application/timestamp-query"

		/**
		 * The longest pause a loader makes before it sends a request a second time. A server that is busy for a
		 * moment asks for a second or two, and nobody should have to watch a dialog for a longer pause.
		 */
		private val LONGEST_RETRY_PAUSE = 5.seconds

		/**
		 * The number of redirects a loader follows for one request. One or two lead from an old address to the
		 * new one and from `http` to `https`, and five is what an earlier version of HTTP recommended as the
		 * maximum (RFC 9110, section 15.4). HttpClient follows 50, each with the timeouts and the second try of a
		 * request of its own, so one address in a document could send a loader to as many others.
		 */
		private const val MAX_REDIRECTS = 5

		/** The start of an `http` or `https` URL, however it is written. */
		private val HTTP_SCHEME = Regex("^https?://", RegexOption.IGNORE_CASE)

		/** The login these proxy settings give their proxy, or `null` without a username and a password. */
		private fun ProxyProperties.login(): ProxyLogin? {
			val username = user?.takeIf { it.isNotEmpty() } ?: return null
			val secret = password?.takeIf { it.isNotEmpty() } ?: return null
			return ProxyLogin(host, port, username, Sensitive(String(secret)))
		}
	}
}
