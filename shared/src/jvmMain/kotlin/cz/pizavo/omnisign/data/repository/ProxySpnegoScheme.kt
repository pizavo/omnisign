package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.SystemDefaultDnsResolver
import org.apache.hc.client5.http.auth.CredentialsProvider
import org.apache.hc.client5.http.auth.KerberosConfig
import org.apache.hc.client5.http.impl.auth.SPNegoScheme
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.http.protocol.HttpContext
import org.ietf.jgss.GSSException
import org.ietf.jgss.GSSManager
import java.util.concurrent.CompletionException
import javax.security.auth.Subject

/**
 * HttpClient's `Negotiate` scheme (SPNEGO, carrying Kerberos) for a proxy, its token made with the
 * operating system's Kerberos login that [kerberos] gives.
 *
 * It asks for a ticket to the service `HTTP@` the proxy's host as the proxy setting names it,
 * without looking up a canonical name in DNS and without delegating the user's credentials. Where
 * the GSS-API is the operating system's own ([ProxyKerberos.nativeGss]), as on Windows, that finds
 * the login; elsewhere the token is made under the login the ticket cache holds, and without one
 * the scheme does not answer, so that the refusal of the proxy stands and nothing is logged.
 * HttpClient 5.3 deprecated the scheme and no longer enables it by default.
 *
 * @property kerberos Where the login and the GSS-API come from.
 */
@Suppress("DEPRECATION")
class ProxySpnegoScheme(private val kerberos: ProxyKerberos) :
	SPNegoScheme(KERBEROS_CONFIG, SystemDefaultDnsResolver.INSTANCE) {

	/** The login the ticket cache holds, read once for the challenge, or `null` where none is needed or found. */
	private val ticketCache: Subject? by lazy { if (kerberos.nativeGss) null else kerberos.ticketCacheLogin() }

	override fun getManager(): GSSManager = kerberos.gssManager()

	override fun isResponseReady(
		host: HttpHost,
		credentialsProvider: CredentialsProvider,
		context: HttpContext?,
	): Boolean =
		super.isResponseReady(host, credentialsProvider, context) && (kerberos.nativeGss || ticketCache != null)

	override fun generateToken(input: ByteArray?, serviceName: String, authServer: String): ByteArray {
		val subject = ticketCache ?: return super.generateToken(input, serviceName, authServer)
		return try {
			Subject.callAs(subject) { super.generateToken(input, serviceName, authServer) }
		} catch (e: CompletionException) {
			throw e.cause as? GSSException ?: e
		}
	}

	companion object {
		/** Ticket for the proxy's host as named, no DNS canonicalisation, no credential delegation. */
		private val KERBEROS_CONFIG: KerberosConfig = KerberosConfig.custom()
			.setStripPort(true)
			.setUseCanonicalHostname(false)
			.setRequestDelegCreds(KerberosConfig.Option.DISABLE)
			.build()
	}
}
