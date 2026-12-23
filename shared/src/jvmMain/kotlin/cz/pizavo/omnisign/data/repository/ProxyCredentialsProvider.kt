package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.AuthScope
import org.apache.hc.client5.http.auth.Credentials
import org.apache.hc.client5.http.auth.CredentialsProvider
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * The credentials a [ProxyAuthDataLoader] hands HttpClient: those of [logins] for the proxy each
 * names, in the form the scheme the proxy asks for takes (see [ProxyLogin.credentialsFor]), and for
 * every other host those of [targets], the servers DSS logs in to itself, such as a timestamp
 * server.
 *
 * @property targets The credentials DSS keeps for the servers it requests from.
 * @property logins The logins of the proxies the loader may go through.
 */
class ProxyCredentialsProvider(
	private val targets: CredentialsProvider,
	private val logins: List<ProxyLogin>,
) : CredentialsProvider {

	override fun getCredentials(authScope: AuthScope, context: HttpContext?): Credentials? =
		logins.firstOrNull { it.matches(authScope.host, authScope.port) }?.credentialsFor(authScope.schemeName)
			?: targets.getCredentials(authScope, context)
}
