package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.commons.CommonsHttpClientResponseHandler
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.SystemDefaultDnsResolver
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.ChainElement
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.client5.http.io.HttpClientConnectionManager
import org.apache.hc.client5.http.routing.RoutingSupport
import org.apache.hc.core5.http.HttpEntity
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.util.TimeValue
import org.apache.hc.core5.util.Timeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The [DataLoader] behind the [DefaultAIASource] of every certificate verifier [DssServiceFactory]
 * builds. DSS uses it to download a certificate's issuer from the URL in the certificate's Authority
 * Information Access extension when it cannot find that issuer in the document or among the trusted
 * certificates.
 *
 * Those URLs come from the certificates in the document being processed, so from whoever made the
 * document, and DSS follows them before it knows whether the chain is trusted. Every download is
 * therefore held to limits that a hostile URL cannot get around:
 * - Only `http` and `https` URLs are fetched; `file`, `ftp`, `ldap` and any other scheme is refused.
 * - [timeoutMillis] bounds the whole download, whatever it waits for: the name lookup, the connection,
 *   a server that answers a byte at a time, or the pause a server asks for before another try. Connecting
 *   to one address gets at most [RevocationDataLoader.MAX_CONNECT_TIMEOUT_MILLIS] of it.
 * - A download follows at most [MAX_REDIRECTS] redirects.
 * - A body larger than [maxResponseBytes] ends the download, without reading the rest.
 * - Unless [allowPrivateAddresses] is set, a host is reached only on its public addresses (see
 *   [PublicAddressDnsResolver]), which holds for every redirect as well.
 * - All downloads together keep to [budget]: their time, number and size are limited, an address is asked
 *   once, and a server that did not answer is not asked again, for a redirect either. A redirect does not
 *   count as an address, only its time does. A loader therefore serves one document operation.
 *
 * A download goes through [proxy], or without one through the proxy the other DSS loaders would
 * take for its URL (see [DssServiceFactory.applyProxy]). Unless [allowPrivateAddresses] is set, the
 * target of a download through a proxy must be written in its usual form and have public addresses
 * only, which [PublicTargetRoutePlanner] checks before the request goes out.
 *
 * The loader only downloads: [post] is refused.
 *
 * @param timeoutMillis Limit, in milliseconds, on one download.
 * @param allowPrivateAddresses Whether a download may reach loopback, private-network, link-local
 *   and other non-public addresses. The desktop app and the CLI allow them, so an issuer published
 *   on an internal network can still be found; the server does not, unless its `server.yml` says so.
 * @param maxResponseBytes Largest body accepted. An issuer certificate, or a PKCS#7 bundle of a few,
 *   takes a few kilobytes.
 * @param resolver Resolves host names before [PublicAddressDnsResolver] filters them, the system's
 *   resolver unless a test needs one that never asks DNS.
 * @param proxy The proxy the configuration sets, or `null` for the one the JVM's proxy selector
 *   names.
 * @param loginGuard Withholds a login the proxy has refused, shared with the other loaders of the program.
 * @param budget What the operation the loader serves may download in all.
 */
class AiaDataLoader(
	timeoutMillis: Int,
	allowPrivateAddresses: Boolean,
	maxResponseBytes: Int = MAX_RESPONSE_BYTES,
	resolver: DnsResolver = SystemDefaultDnsResolver.INSTANCE,
	proxy: ProxyConfig? = null,
	loginGuard: ProxyLoginGuard = ProxyLoginGuard(),
	budget: AiaDownloadBudget = AiaDownloadBudget(),
) : DataLoader {

	private val http =
		BoundedHttpLoader(timeoutMillis, allowPrivateAddresses, maxResponseBytes, resolver, proxy, loginGuard, budget)

	/**
	 * Download [url] within the limits described on the class.
	 *
	 * @throws DSSExternalResourceException When [url] is not an `http` or `https` URL, the download
	 *   fails, or it breaks a limit.
	 */
	override fun get(url: String): ByteArray = http.get(url)

	/**
	 * Download the first of [urlStrings] that answers with content, trying them in order, each within
	 * the limits described on the class.
	 *
	 * @throws eu.europa.esig.dss.spi.exception.DSSDataLoaderMultipleException When none does, with the
	 *   failure of each URL.
	 */
	override fun get(urlStrings: List<String>): DataLoader.DataAndUrl = http.get(urlStrings)

	/** Always refused: issuer certificates are only ever downloaded. */
	override fun post(url: String, content: ByteArray): ByteArray =
		throw UnsupportedOperationException("The AIA data loader only downloads issuer certificates")

	/** Ignored: a download sends no body, so there is no content type to set. */
	override fun setContentType(contentType: String?) = Unit

	companion object {

		/** Default [maxResponseBytes]: 1 MiB, a few hundred times the size of a typical issuer bundle. */
		const val MAX_RESPONSE_BYTES = 1024 * 1024

		/**
		 * How many redirects one download follows. HttpClient follows 50 unless told otherwise, so one address
		 * could send the loader to as many others. An authority that has moved its certificates redirects once
		 * or twice, to another name or to `https`, and five is what an earlier version of HTTP recommended as
		 * the maximum (RFC 9110, section 15.4).
		 */
		private const val MAX_REDIRECTS = 5

		/** Size of each read from a response body. */
		private const val READ_CHUNK_BYTES = 8 * 1024

		/** Whether [url] parses as an absolute `http` or `https` URL. */
		private fun isHttpUrl(url: String): Boolean {
			val scheme = try {
				URI(url.trim()).scheme
			} catch (_: URISyntaxException) {
				null
			}
			return scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)
		}
	}

	/**
	 * The [ProxyAuthDataLoader] that does the downloading for [AiaDataLoader]. It keeps DSS's own HTTP
	 * client set-up (TLS, request configuration, redirects) and the proxy authentication schemes of
	 * [ProxyAuthDataLoader], and adds the limits: it replaces
	 * [CommonsDataLoader.get] for single URLs and, when private addresses are not allowed, installs a
	 * [PublicAddressDnsResolver] in the connection manager and a [PublicTargetRoutePlanner] in the
	 * client. [CommonsDataLoader.get] for a list of URLs ends up in the replaced method for each one.
	 */
	private class BoundedHttpLoader(
		private val timeoutMillis: Int,
		private val allowPrivateAddresses: Boolean,
		private val maxResponseBytes: Int,
		private val resolver: DnsResolver,
		private val proxy: ProxyConfig?,
		loginGuard: ProxyLoginGuard,
		private val budget: AiaDownloadBudget,
	) : ProxyAuthDataLoader(loginGuard = loginGuard, documentNamesServer = true, followsToHttp = true) {

		init {
			timeoutConnection = minOf(timeoutMillis, RevocationDataLoader.MAX_CONNECT_TIMEOUT_MILLIS)
			timeoutConnectionRequest = timeoutMillis
			timeoutResponse = timeoutMillis
			timeoutSocket = timeoutMillis
			DssServiceFactory.applyProxy(this, proxy)
		}

		/**
		 * The client builder [CommonsDataLoader] sets up for [url], with a [PublicTargetRoutePlanner] in
		 * place of its route planner when private addresses are not allowed. The planner takes the
		 * proxy [proxy] sets as DSS's own planner would ([ProxyConfigSelector]), and DSS has already
		 * given the builder the proxy's credentials.
		 */
		override fun getHttpClientBuilder(url: String): HttpClientBuilder {
			val builder = super.getHttpClientBuilder(url)
			if (allowPrivateAddresses) return builder
			return builder.setRoutePlanner(PublicTargetRoutePlanner(proxy?.let(::ProxyConfigSelector), resolver))
		}

		/** The request configuration [CommonsDataLoader] sets up, with at most [MAX_REDIRECTS] redirects. */
		override fun getRequestConfigBuilder(): RequestConfig.Builder =
			super.getRequestConfigBuilder().setMaxRedirects(MAX_REDIRECTS)

		/**
		 * Download [urlString] within [timeoutMillis] and what is left of [budget], refusing anything but
		 * `http` and `https`.
		 *
		 * @throws DSSExternalResourceException When the URL is refused, the download fails, it takes
		 *   too long, or its body is too large.
		 */
		override fun get(urlString: String): ByteArray {
			if (!isHttpUrl(urlString)) {
				throw DSSExternalResourceException(
					"Refused to download '$urlString': issuer certificates are downloaded only over http and https"
				)
			}
			val request = try {
				getHttpRequest(urlString)
			} catch (e: URISyntaxException) {
				throw DSSExternalResourceException("Unable to download '$urlString': ${e.message}", e)
			}
			val server = serverOf(getHttpHost(request))
			return budget.download(urlString, server) { timeLeft ->
				downloadWithin(minOf(timeoutMillis.milliseconds, timeLeft), urlString, request, server)
			}
		}

		/**
		 * Download [urlString] with [request] on a thread of its own, and give up on it once [limit] has
		 * passed. That cancels the request, which closes its connection, and interrupts the thread, which
		 * ends a pause before another try. A name lookup can be ended by neither, so the thread may finish
		 * one after the caller has gone on.
		 *
		 * The server the download was then waiting for, [server] or one it redirected to, is not asked
		 * again. When it was the proxy's answer the download still waited for, the error says so
		 * ([ProxyNoAnswerException]).
		 */
		private fun downloadWithin(limit: Duration, urlString: String, request: HttpGet, server: String): ByteArray {
			val step = AtomicReference(DownloadStep(server))
			val download = FutureTask { execute(urlString, request, step) }
			thread(isDaemon = true, name = "aia-download") { download.run() }
			try {
				return download.get(limit.inWholeNanoseconds, TimeUnit.NANOSECONDS)
			} catch (e: ExecutionException) {
				throw e.cause ?: e
			} catch (e: TimeoutException) {
				val reached = step.get()
				budget.unreachableServers.add(reached.server)
				val pending = reached.tunnel?.takeIf { it.isPending }
				val silentProxy = pending?.let { ProxyNoAnswerException(it, e, timedOut = true) }
				throw DSSExternalResourceException(
					"Unable to download '$urlString': " +
							(silentProxy?.message ?: "it took longer than ${limit.inWholeMilliseconds} ms"),
					silentProxy ?: e,
				)
			} catch (e: InterruptedException) {
				Thread.currentThread().interrupt()
				throw DSSExternalResourceException("Unable to download '$urlString': the operation was cancelled", e)
			} finally {
				request.cancel()
				download.cancel(true)
			}
		}

		/**
		 * Send [request] for [urlString] and read the answer. Just before the client connects to a server,
		 * [step] is set to it, and one that did not answer earlier in the operation is skipped, which
		 * covers the server of every redirect too.
		 */
		private fun execute(urlString: String, request: HttpGet, step: AtomicReference<DownloadStep>): ByteArray {
			var client: CloseableHttpClient? = null
			try {
				client = getHttpClientBuilder(urlString)
					.addExecInterceptorBefore(
						ChainElement.CONNECT.name,
						"unreachable-servers",
					) { message, scope, chain ->
						val server = serverOf(scope.route.targetHost)
						val tunnel = if (scope.route.isTunnelled) ProxyTunnelAttempt.of(scope.clientContext) else null
						step.set(DownloadStep(server, tunnel))
						budget.unreachableServers.askUnlessUnreachable(server, { it is SocketTimeoutException }) {
							chain.proceed(message, scope)
						}
					}
					.build()
				val target = getHttpHost(request)
				return client.execute(
					target,
					request,
					getHttpContext(target),
					CappedResponseHandler(request, maxResponseBytes),
				)
			} catch (e: IOException) {
				throw DSSExternalResourceException(
					"Unable to download '$urlString': ${e.message ?: e.javaClass.simpleName}", e
				)
			} finally {
				closeQuietly(request, client)
			}
		}

		/** The scheme, name and port of [host], the default port included, as [UnreachableServers] holds a server. */
		private fun serverOf(host: HttpHost): String = RoutingSupport.normalize(host, null).toURI()

		/**
		 * The connection manager [CommonsDataLoader] builds, with a [PublicAddressDnsResolver] added
		 * when private addresses are not allowed.
		 */
		override fun getConnectionManager(): HttpClientConnectionManager {
			val builder = PoolingHttpClientConnectionManagerBuilder.create()
				.setTlsSocketStrategy(tlsSocketStrategy)
				.setDefaultSocketConfig(socketConfig)
				.setMaxConnTotal(connectionsMaxTotal)
				.setMaxConnPerRoute(connectionsMaxPerRoute)
				.setDefaultConnectionConfig(
					ConnectionConfig.custom()
						.setConnectTimeout(Timeout.ofMilliseconds(timeoutConnection.toLong()))
						.setTimeToLive(TimeValue.ofMilliseconds(connectionTimeToLive.toLong()))
						.build()
				)
			if (!allowPrivateAddresses) {
				builder.setDnsResolver(PublicAddressDnsResolver(resolver))
			}
			return builder.build()
		}
	}

	/**
	 * How far a download has come, for the thread that gives up on it.
	 *
	 * @property server The server the client connects to, that of the URL or one it redirected to.
	 * @property tunnel The attempt to get a tunnel to [server] from a proxy, or `null` when it needs none.
	 */
	private class DownloadStep(val server: String, val tunnel: ProxyTunnelAttempt? = null)

	/**
	 * Response handler that accepts what DSS's own accepts, a `200 OK`, and reads at most [maxBytes]
	 * of its body.
	 *
	 * A longer body cancels [request] before the error is raised. Closing the body stream would
	 * otherwise read the rest of it, so a server sending without end would hold the caller after all.
	 */
	private class CappedResponseHandler(
		private val request: HttpUriRequestBase,
		private val maxBytes: Int,
	) : CommonsHttpClientResponseHandler() {

		/**
		 * Read the body of [responseEntity] up to [maxBytes].
		 *
		 * @throws IOException When the body is larger, or reading it fails.
		 */
		override fun getContent(responseEntity: HttpEntity): ByteArray {
			if (responseEntity.contentLength > maxBytes) tooLarge()
			val body = ByteArrayOutputStream()
			val chunk = ByteArray(READ_CHUNK_BYTES)
			responseEntity.content.use { stream ->
				var read = stream.read(chunk)
				while (read >= 0) {
					if (body.size() + read > maxBytes) tooLarge()
					body.write(chunk, 0, read)
					read = stream.read(chunk)
				}
			}
			return body.toByteArray()
		}

		/** Cancel [request], so the rest of the body is never read, and fail. */
		private fun tooLarge(): Nothing {
			request.cancel()
			throw IOException("the response is larger than $maxBytes bytes")
		}
	}
}
