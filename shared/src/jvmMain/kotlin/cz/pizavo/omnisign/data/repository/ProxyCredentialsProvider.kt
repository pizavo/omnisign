package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.AuthScope
import org.apache.hc.client5.http.auth.Credentials
import org.apache.hc.client5.http.auth.CredentialsProvider
import org.apache.hc.core5.http.protocol.HttpContext

/**
 * The credentials a [ProxyAuthDataLoader] hands HttpClient. The proxy on the request's route gets
 * those of its [ProxyLoginAttempt], in the form the scheme it asks for takes, or none while its
 * login is withheld. Every other host gets those of [targets], the servers DSS logs in to itself,
 * such as a timestamp server.
 *
 * @property targets The credentials DSS keeps for the servers it requests from.
 */
class ProxyCredentialsProvider(private val targets: CredentialsProvider) : CredentialsProvider {

	override fun getCredentials(authScope: AuthScope, context: HttpContext?): Credentials? {
		val attempt = ProxyLoginAttempt.of(context)?.takeIf { it.login.matches(authScope.host, authScope.port) }
			?: return targets.getCredentials(authScope, context)
		return attempt.credentialsFor(authScope.schemeName)
	}
}
