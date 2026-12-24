package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.AuthenticationException
import org.apache.hc.core5.http.HttpHost

/**
 * A request for an `http` server failed because the proxy on its route asks for a login, and none is
 * configured for it ([ProxyLoginExec]). Its answer would otherwise count as the server's, which never got the
 * request.
 *
 * @param proxy The proxy that asks for the login.
 */
class ProxyLoginRequiredException(proxy: HttpHost) : AuthenticationException(
	"The proxy ${proxy.toHostString()} asks for a login, and OmniSign has none that it accepts"
)
