package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.impl.ChainElement
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Hashtable
import java.util.concurrent.ConcurrentHashMap

/**
 * The data loader of the OCSP source and of the CRL source of every certificate verifier
 * [DssServiceFactory] builds. It keeps servers that no longer exist from holding up an operation.
 *
 * The certificates of an old signature name the servers their authority ran at the time, and the
 * trusted lists can add more. DSS asks them one after another, and all of them again for the next
 * certificate. A server that is gone mostly leaves a connection unanswered instead of refusing it,
 * which takes Windows about 21 seconds to give up on. This loader therefore:
 * - gives up after [MAX_CONNECT_TIMEOUT_MILLIS] on a server that does not accept a connection, or does
 *   not answer the TLS handshake of an `https` URL, however long the configured timeout is. A server
 *   that did accept the connection still gets the whole timeout to answer a request;
 * - does not ask a server again that accepted no connection. [DssServiceFactory] builds new loaders
 *   for each operation, so the next operation does ask it;
 * - holds `ldap` and `ftp` URLs to the timeouts too. DSS sets none for them, so a server that
 *   accepted the connection and never answered would hold up the operation for good.
 *
 * A request that goes through a proxy connects to the proxy alone, so there the first two hold for the
 * proxy. How long the proxy tries a server that is gone is up to the proxy, within the timeout, and a
 * server it could not reach is asked for again, as its answer does not tell one that is gone from one
 * that was slow. LDAP goes past the proxy, and FTP through the one the JVM's proxy selector names.
 *
 * @param timeoutMillis Limit, in milliseconds, on each wait for an answer and, where it is shorter
 *   than [MAX_CONNECT_TIMEOUT_MILLIS], on connecting.
 * @param contentType The content type of the body the loader posts, or `null` when it only downloads.
 * @param loginGuard Withholds a login the proxy has refused, shared with the other loaders of the program.
 */
class RevocationDataLoader(
	timeoutMillis: Int,
	contentType: String? = null,
	loginGuard: ProxyLoginGuard = ProxyLoginGuard(),
) : ProxyAuthDataLoader(contentType, loginGuard = loginGuard, followsToHttp = true) {

	private val unreachableServers: MutableSet<String> = ConcurrentHashMap.newKeySet()

	init {
		DssServiceFactory.applyTimeout(this, timeoutMillis)
		timeoutConnection = minOf(timeoutMillis, MAX_CONNECT_TIMEOUT_MILLIS)
	}

	/**
	 * The client builder [ProxyAuthDataLoader] sets up, with a check for [unreachableServers] just
	 * before the client connects, where it also covers a server that another one redirects to. The
	 * server that counts is the one the client connects to: the proxy, where the request takes one.
	 */
	override fun getHttpClientBuilder(url: String): HttpClientBuilder =
		super.getHttpClientBuilder(url).addExecInterceptorBefore(
			ChainElement.CONNECT.name,
			"unreachable-servers",
		) { request, scope, chain ->
			val route = scope.route
			val server = route.proxyHost?.let { "The proxy ${it.toURI()}" } ?: route.targetHost.toURI()
			askUnlessUnreachable(server, { it is ConnectTimeoutException }) {
				chain.proceed(request, scope)
			}
		}

	/** Download [urlString] over LDAP, unless its server is one of the [unreachableServers]. */
	override fun ldapGet(urlString: String): ByteArray =
		askUnlessUnreachable(LDAP_SERVER.find(urlString)?.value ?: urlString, { it is SocketTimeoutException }) {
			super.ldapGet(urlString)
		}

	/** The LDAP environment [ProxyAuthDataLoader] sets up, with this loader's timeouts. */
	override fun initLdapContextEnvironment(): Hashtable<String, String> =
		super.initLdapContextEnvironment().apply {
			put("com.sun.jndi.ldap.connect.timeout", timeoutConnection.toString())
			put("com.sun.jndi.ldap.read.timeout", timeoutResponse.toString())
		}

	/**
	 * Download [urlString] over FTP, or read it when it is a `file` URL, which [ProxyAuthDataLoader]
	 * passes on to this method, within this loader's timeouts.
	 *
	 * @throws DSSExternalResourceException When the download fails or takes too long.
	 */
	override fun ftpGet(urlString: String): ByteArray =
		try {
			val connection = URI(urlString).toURL().openConnection()
			connection.connectTimeout = timeoutConnection
			connection.readTimeout = timeoutSocket
			connection.getInputStream().use { it.readBytes() }
		} catch (e: Exception) {
			throw DSSExternalResourceException("Unable to retrieve '$urlString': ${e.message}", e)
		}

	/**
	 * Run [ask], which asks [server] for data, unless [server] is one of the [unreachableServers]. It
	 * becomes one when [ask] fails because no connection came about.
	 *
	 * @param isConnectTimeout Whether an error says that [server] left the connection unanswered,
	 *   which HTTP and LDAP report with different exceptions.
	 * @throws DSSExternalResourceException When [server] accepted no connection before.
	 */
	private fun <T> askUnlessUnreachable(
		server: String,
		isConnectTimeout: (Throwable) -> Boolean,
		ask: () -> T,
	): T {
		if (server in unreachableServers) {
			throw DSSExternalResourceException("$server is skipped, as it accepted no connection earlier in this operation")
		}
		try {
			return ask()
		} catch (e: Exception) {
			val noConnection = generateSequence<Throwable>(e) { it.cause }.any {
				it is ConnectException || it is NoRouteToHostException || it is UnknownHostException || isConnectTimeout(it)
			}
			if (noConnection) unreachableServers += server
			throw e
		}
	}

	companion object {
		/**
		 * The longest wait for a server to accept a connection on one of its addresses. A server that is
		 * there does so in a fraction of it, and the rest leaves time for a lost packet to be sent again.
		 */
		const val MAX_CONNECT_TIMEOUT_MILLIS = 5_000

		/** The scheme, host and port at the start of an LDAP URL, which need not be a valid URI after them. */
		private val LDAP_SERVER = Regex("^[^:/]+://[^/?]*")
	}
}
