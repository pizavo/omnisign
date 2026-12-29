package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.http.ResponseEnvelope
import eu.europa.esig.dss.service.http.commons.CommonsHttpClientResponseHandler
import eu.europa.esig.dss.spi.client.http.Protocol
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.github.oshai.kotlinlogging.KotlinLogging
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.auth.StandardAuthScheme
import org.apache.hc.client5.http.classic.ExecChain
import org.apache.hc.client5.http.classic.methods.HttpUriRequest
import org.apache.hc.client5.http.impl.ChainElement
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpEntity
import org.apache.hc.core5.http.HttpStatus
import org.apache.hc.core5.http.io.entity.InputStreamEntity
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Hashtable

private val logger = KotlinLogging.logger {}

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
 * It takes every address DSS can read ([READ_PROTOCOLS]), as the certificate or the trusted list that names it
 * decides where its revocation data lies.
 *
 * What all requests of an operation may take together, and which of them are answered from memory, is up to
 * [budget]. It gives up on a request that is running when the time is over, wherever that request then waits: for
 * headers that come a byte at a time, for the body of a refusal, or in the pause before another try.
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
 * @param budget What the operation the loader serves may fetch in all.
 */
class RevocationDataLoader(
	timeoutMillis: Int,
	contentType: String? = null,
	loginGuard: ProxyLoginGuard = ProxyLoginGuard(),
	private val budget: RevocationDownloadBudget = RevocationDownloadBudget(),
) : ProxyAuthDataLoader(contentType, loginGuard = loginGuard, followsToHttp = true) {

	private val unreachableServers = UnreachableServers("accepted no connection")

	/** Ends the HTTP request that was sent last, and closes its connection without reading the rest of the answer. */
	@Volatile
	private var abort: () -> Unit = {}

	init {
		acceptedProtocols = READ_PROTOCOLS
		httpClientResponseHandler = BudgetedResponseHandler()
		DssServiceFactory.applyTimeout(this, timeoutMillis)
		timeoutConnection = minOf(timeoutMillis, MAX_CONNECT_TIMEOUT_MILLIS)
	}

	/** Download [url], or give what it answered before, within the [budget] and the current [DocumentWork]. */
	override fun get(url: String): ByteArray =
		budget.fetch(url, abort = { abort() }) { super.get(url) }
			.also { DocumentWork.current()?.checkBeforeReading(it) }

	/**
	 * Post [content] to [url], or give what it answered to the same request before, within the [budget] and the
	 * current [DocumentWork].
	 */
	override fun post(url: String, content: ByteArray): ByteArray =
		budget.fetch(url, content, { abort() }) { super.post(url, content) }
			.also { DocumentWork.current()?.checkBeforeReading(it) }

	/**
	 * Send [httpRequest] as DSS does, and note how to end it. The [budget] interrupts this thread before it ends
	 * the request, so a request it gave up on while it was still being prepared gets no connection.
	 */
	override fun executeHttpRequest(
		client: CloseableHttpClient,
		httpRequest: HttpUriRequest,
		includeResponseDetails: Boolean,
		includeResponseBody: Boolean,
	): ResponseEnvelope {
		abort = httpRequest::abort
		return super.executeHttpRequest(client, httpRequest, includeResponseDetails, includeResponseBody)
	}

	/**
	 * The client builder [ProxyAuthDataLoader] sets up, with a check for [unreachableServers] just
	 * before the client connects, where it also covers a server that another one redirects to. The
	 * server that counts is the one the client connects to: the proxy, where the request takes one.
	 *
	 * There the body of an answer that is not the final one is dropped as well ([dropBody]).
	 */
	override fun getHttpClientBuilder(url: String): HttpClientBuilder =
		super.getHttpClientBuilder(url).addExecInterceptorBefore(
			ChainElement.CONNECT.name,
			"unreachable-servers",
		) { request, scope, chain ->
			val route = scope.route
			val server = route.proxyHost?.let { "The proxy ${it.toURI()}" } ?: route.targetHost.toURI()
			unreachableServers.askUnlessUnreachable(server, { it is ConnectTimeoutException }) {
				chain.proceed(request, scope)
			}.also { dropBody(it, scope) }
		}

	/**
	 * Read and drop the body of [response] within the [budget], unless it is the answer itself.
	 *
	 * HttpClient reads the body of a redirect, of a refusal and of a proxy's question for a login to its end, to use
	 * the connection again, and looks at neither its size nor the time that takes. What the body says does not
	 * matter, so one that cannot be read to its end only costs the connection. In the middle of an `NTLM` login it
	 * fails the request, as the next message of the login counts on that connection alone: on another one the proxy
	 * would refuse a good password.
	 *
	 * An empty body takes its place, not none: HttpClient follows a redirect to the same server on the connection
	 * whose answer it has read to the end, and closes that of an answer without a body.
	 */
	@Suppress("DEPRECATION")
	private fun dropBody(response: ClassicHttpResponse, scope: ExecChain.Scope) {
		val body = response.entity?.takeIf { it.isStreaming } ?: return
		if (response.code == HttpStatus.SC_OK) return
		try {
			body.content.use { budget.skip(it) { scope.execRuntime.disconnectEndpoint() } }
		} catch (e: IOException) {
			if (response.continuesProxyLogin(StandardAuthScheme.NTLM)) throw e
			logger.debug { "The body of an answer with status ${response.code} broke off: ${e.message}" }
		}
		response.entity = InputStreamEntity(InputStream.nullInputStream(), 0, null)
	}

	/** Download [urlString] over LDAP, unless its server is one of the [unreachableServers]. */
	override fun ldapGet(urlString: String): ByteArray =
		unreachableServers.askUnlessUnreachable(
			LDAP_SERVER.find(urlString)?.value ?: urlString,
			{ it is SocketTimeoutException },
		) {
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
			connection.getInputStream().use { budget.read(it) }
		} catch (e: Exception) {
			throw DSSExternalResourceException("Unable to retrieve '$urlString': ${e.message}", e)
		}

	/** DSS's response handler, except that the body is read within the [budget]. */
	private inner class BudgetedResponseHandler : CommonsHttpClientResponseHandler() {

		/** The body of [responseEntity], unpacked, unless it breaks a limit, which closes the connection. */
		override fun getContent(responseEntity: HttpEntity): ByteArray =
			responseEntity.content.use { body -> budget.read(body) { abort() } }
	}

	companion object {
		/**
		 * The longest wait for a server to accept a connection on one of its addresses. A server that is
		 * there does so in a fraction of it, and the rest leaves time for a lost packet to be sent again.
		 */
		const val MAX_CONNECT_TIMEOUT_MILLIS = 5_000

		/** The protocols of the addresses revocation data is read from. */
		private val READ_PROTOCOLS = listOf(Protocol.HTTP, Protocol.HTTPS, Protocol.LDAP, Protocol.FTP, Protocol.FILE)

		/** The scheme, host and port at the start of an LDAP URL, which need not be a valid URI after them. */
		private val LDAP_SERVER = Regex("^[^:/]+://[^/?]*")
	}
}
