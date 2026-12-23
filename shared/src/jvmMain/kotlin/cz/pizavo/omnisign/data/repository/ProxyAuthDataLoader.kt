package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import org.apache.hc.client5.http.impl.ChainElement
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder

/**
 * A DSS [CommonsDataLoader] whose client answers a proxy's challenge in whichever of `NTLM`,
 * `Digest`, `Basic` and `Negotiate` the proxy offers. DSS's own loader answers `Basic` and `Digest`
 * alone, so a proxy that takes only a Windows login refused it.
 *
 * The proxy the configuration sets ([getProxyConfig]) is sent its username and password
 * ([ProxyLogin]). `Negotiate` needs neither and uses the operating system's Kerberos login
 * ([ProxySpnegoScheme]). It comes last for a proxy that has a login, and is all that a proxy without
 * one gets ([proxyAuthSchemes]).
 *
 * The servers the loader requests from, such as a timestamp server, get the credentials DSS keeps
 * for them, in the schemes DSS uses ([SERVER_AUTH_SCHEMES]). None of them can ask for `Negotiate`,
 * `NTLM` or a proxy's login, not even with a `407` that only a proxy should send ([ProxySchemesExec]).
 *
 * Every DSS loader [DssServiceFactory] and [TrustedSourceRegistry] build is one, with the content
 * type of the request it sends: [OCSP_REQUEST] for OCSP, [TIMESTAMP_QUERY] for a timestamp server,
 * and none for downloads.
 *
 * @param contentType The content type of the body the loader posts, or `null` when it only downloads.
 * @property kerberos Where `Negotiate` gets its Kerberos login and its GSS-API: the operating
 *   system's, or fakes in specs, which must never use the machine's real login.
 */
open class ProxyAuthDataLoader(
	contentType: String? = null,
	private val kerberos: ProxyKerberos = ProxyKerberos(),
) : CommonsDataLoader(contentType) {

	init {
		targetPreferredAuthSchemes = SERVER_AUTH_SCHEMES
	}

	override fun getHttpClientBuilder(url: String): HttpClientBuilder {
		val logins = proxyLogins()
		return super.getHttpClientBuilder(url)
			.setDefaultAuthSchemeRegistry(proxyAuthSchemeRegistry(kerberos))
			.setDefaultCredentialsProvider(ProxyCredentialsProvider(credentialsProvider, logins))
			.addExecInterceptorBefore(
				ChainElement.CONNECT.name, "proxy-schemes", ProxySchemesExec(logins, tunnelUp = false)
			)
			.addExecInterceptorBefore(
				ChainElement.MAIN_TRANSPORT.name, "tunnel-schemes", ProxySchemesExec(logins, tunnelUp = true)
			)
	}

	/** The logins of the proxies the configuration sets, those that have a username and a password. */
	protected open fun proxyLogins(): List<ProxyLogin> =
		listOfNotNull(proxyConfig?.httpProperties, proxyConfig?.httpsProperties).mapNotNull { it.login() }.distinct()

	companion object {
		/** The content type of an OCSP request, as DSS's own OCSP loader sends it. */
		const val OCSP_REQUEST = "application/ocsp-request"

		/** The content type of a timestamp request, as DSS's own timestamp loader sends it. */
		const val TIMESTAMP_QUERY = "application/timestamp-query"

		/** The login these proxy settings give their proxy, or `null` without a username and a password. */
		private fun ProxyProperties.login(): ProxyLogin? {
			val username = user?.takeIf { it.isNotEmpty() } ?: return null
			val secret = password?.takeIf { it.isNotEmpty() } ?: return null
			return ProxyLogin(host, port, username, Sensitive(String(secret)))
		}
	}
}
