package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.value.byteSizeText
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import org.apache.hc.client5.http.HttpRoute
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.config.TlsConfig
import org.apache.hc.client5.http.impl.ChainElement
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager
import org.apache.hc.client5.http.io.HttpClientConnectionManager
import org.apache.hc.client5.http.routing.RoutingSupport
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpEntity
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.util.TimeValue
import org.apache.hc.core5.util.Timeout
import java.io.IOException
import java.net.ProxySelector
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeoutException
import kotlin.time.Duration

/** What [URI] refuses in a URL although servers take it: some ASCII characters, and a `%` that starts no escape. */
private val REFUSED_IN_URI = Regex("""[ "<>\\^`{|}]|%(?![0-9A-Fa-f]{2})""")

/**
 * This URL as a [URI], with the characters escaped behind its host that [URI] would refuse, such as a `|` in the query.
 * The host stays as it is: an IPv6 address may have a `%` before the name of its interface.
 */
private fun String.toUri(): URI {
	val hostEnd = indexOfAny(charArrayOf('/', '?', '#'), startIndex = indexOf("://") + "://".length)
	if (hostEnd < 0) return URI(this)
	return URI(take(hostEnd) + REFUSED_IN_URI.replace(drop(hostEnd)) { "%%%02X".format(it.value.single().code) })
}

/**
 * One request of an [OutboundHttpClient], sent by [execute], which another thread can [cancel].
 *
 * @param request What to send.
 * @param proxy The proxy the configuration sets, or `null` for the one [proxySelector] names.
 * @param loginGuard Withholds a login the proxy has refused.
 * @param proxySelector The selector that names the proxy when [proxy] is `null`.
 * @param maxBodyBytes The most the body of the answer may hold.
 */
class OutboundHttpCall internal constructor(
	private val request: OutboundHttpRequest,
	private val proxy: ProxyConfig?,
	loginGuard: ProxyLoginGuard,
	proxySelector: () -> ProxySelector?,
	private val maxBodyBytes: Int = MAX_BODY_BYTES,
) {
	private val uri = request.url.toUri()

	private val loader = Loader(loginGuard, proxySelector)

	private val message = HttpUriRequestBase(request.method, uri).apply {
		request.headers.forEach { (name, value) -> addHeader(name, value) }
		request.body?.let { entity = ByteArrayEntity(it, null) }
	}

	/** The attempt to get a tunnel from a proxy, once the request has come that far, or `null` when it needs none. */
	@Volatile
	private var tunnel: ProxyTunnelAttempt? = null

	/**
	 * Send the request and wait for the whole answer, for as long as the timeouts of the request allow. A server that
	 * keeps sending a little at a time can hold the answer up for longer; a limit for the whole, or [cancel], ends that
	 * too. The answer is held in memory, so one whose body is larger than [maxBodyBytes] is given up.
	 *
	 * @return The server's answer, whatever its status.
	 * @throws OutboundProxyException When the request did not get through its proxy, or would have shown it a request
	 *   for an `http` URL.
	 * @throws IOException When the request fails in another way, or was cancelled.
	 */
	@Throws(IOException::class)
	fun execute(): OutboundHttpResponse = try {
		loader.send()
	} catch (e: IOException) {
		throw e.proxyFailure()?.let { OutboundProxyException(it, e) } ?: e
	}

	/**
	 * Send the request as the other [execute] does, on a thread of its own, and [cancel] it when the whole answer has
	 * not come within [limit].
	 *
	 * @throws OutboundProxyException As the other does, and when the request still waited for its proxy at the end.
	 * @throws SocketTimeoutException When the limit has passed, or a timeout of the request.
	 */
	@Throws(IOException::class)
	fun execute(limit: Duration): OutboundHttpResponse {
		var blamed: OutboundProxyException? = null
		return try {
			downloadWithin(limit, "omnisign-outbound-call", abort = { blamed = cancel() }) { execute() }
		} catch (_: TimeoutException) {
			throw blamed ?: SocketTimeoutException("The answer was not complete within $limit")
		}
	}

	/**
	 * End the request, which closes its connection, so that [execute] fails soon. A name lookup cannot be ended, so
	 * [execute] may only return after one.
	 *
	 * @return What to blame on the proxy when the request still waited for it, to be connected to or to open the tunnel
	 *   to the server, or `null` when the proxy had no part in it.
	 */
	fun cancel(): OutboundProxyException? {
		val held = tunnel?.takeUnless { it.isOpen }?.let { attempt ->
			val cause = SocketTimeoutException("no connection to it came about in time")
			if (attempt.isPending) ProxyNoAnswerException(attempt, cause, timedOut = true)
			else ProxyUnreachableException(attempt.proxy, cause)
		}
		message.cancel()
		return held?.let { OutboundProxyException(it.message.orEmpty(), it) }
	}

	/** What the proxy did wrong, in the words of the failure that says so, or `null` when it was not the proxy. */
	private fun IOException.proxyFailure(): String? = generateSequence<Throwable>(this) { it.cause }
		.lastOrNull {
			val failure = it.transportFailure()
			failure == TransportFailure.PROXY_UNREACHABLE || failure == TransportFailure.PROXY_REFUSED
		}
		?.message

	/**
	 * Refuse to send the request on a [route] that leads through a proxy without a tunnel, as one for an `http` URL
	 * does.
	 */
	private fun refuseToShowProxy(route: HttpRoute) {
		val proxy = route.proxyHost ?: return
		if (route.isTunnelled) return
		throw OutboundProxyException(
			"A request to ${route.targetHost.toHostString()} was not sent, because over http the proxy " +
					"${proxy.toHostString()} could read it and write its answer. Use an https address, or have this " +
					"host reached without the proxy"
		)
	}

	/** The [ProxyAuthDataLoader] whose client sends the request. */
	private inner class Loader(loginGuard: ProxyLoginGuard, proxySelector: () -> ProxySelector?) :
		ProxyAuthDataLoader(proxySelector = proxySelector, loginGuard = loginGuard) {

		init {
			timeoutConnection = request.connectTimeoutMillis
			timeoutConnectionRequest = request.connectTimeoutMillis
			timeoutResponse = request.responseTimeoutMillis
			timeoutSocket = request.responseTimeoutMillis
			isRedirectsEnabled = request.followsRedirects
			DssServiceFactory.applyProxy(this, proxy)
		}

		/** Send the request with a client of its own and read the answer. */
		fun send(): OutboundHttpResponse {
			var client: CloseableHttpClient? = null
			try {
				client = getHttpClientBuilder(uri.toString()).build()
				return client.execute(RoutingSupport.determineHost(message), message, ::read)
			} finally {
				closeQuietly(message, client)
			}
		}

		/** The whole of [response]. */
		private fun read(response: ClassicHttpResponse) = OutboundHttpResponse(
			status = response.code,
			reason = response.reasonPhrase.orEmpty(),
			headers = response.headers.map { it.name to it.value.orEmpty() },
			body = response.entity?.let(::readWhole) ?: ByteArray(0),
		)

		/**
		 * What [body] holds. For one that is too large the request is cancelled, because the client would read the
		 * rest of it, however long that is, to close it.
		 */
		private fun readWhole(body: HttpEntity): ByteArray {
			val content = body.content ?: return ByteArray(0)
			val bytes = content.readNBytes(maxBodyBytes + 1)
			if (bytes.size > maxBodyBytes) {
				message.cancel()
				throw IOException("The answer is larger than ${byteSizeText(maxBodyBytes.toLong())}")
			}
			return bytes
		}

		/**
		 * The client every [ProxyAuthDataLoader] builds, which sends the request once, to the letter: without
		 * cookies and without asking for a compressed answer.
		 */
		override fun getHttpClientBuilder(url: String): HttpClientBuilder = super.getHttpClientBuilder(url)
			.setRetryStrategy(DefaultHttpRequestRetryStrategy(0, TimeValue.ZERO_MILLISECONDS))
			.disableCookieManagement()
			.disableContentCompression()
			.addExecInterceptorBefore(ChainElement.RETRY.name, "nothing-shown-to-proxy") { message, scope, chain ->
				refuseToShowProxy(scope.route)
				chain.proceed(message, scope)
			}
			.addExecInterceptorBefore(ChainElement.CONNECT.name, "tunnel-progress") { message, scope, chain ->
				tunnel = if (scope.route.isTunnelled) ProxyTunnelAttempt.of(scope.clientContext) else null
				chain.proceed(message, scope)
			}

		/** The request settings of every [ProxyAuthDataLoader], without an offer to change to TLS over `http`. */
		override fun getRequestConfigBuilder(): RequestConfig.Builder =
			super.getRequestConfigBuilder().setProtocolUpgradeEnabled(false)

		/** DSS's connection manager, which lets a TLS handshake take as long as any other answer. */
		override fun getConnectionManager(): HttpClientConnectionManager = super.getConnectionManager().apply {
			(this as PoolingHttpClientConnectionManager).setDefaultTlsConfig(
				TlsConfig.custom()
					.setHandshakeTimeout(Timeout.ofMilliseconds(request.responseTimeoutMillis.toLong()))
					.build()
			)
		}
	}

	companion object {
		/**
		 * The most the body of an answer may hold unless told otherwise, 4 MiB: many times what an identity provider
		 * sends, whose JSON documents these answers are.
		 */
		const val MAX_BODY_BYTES = 4 * 1024 * 1024
	}
}
