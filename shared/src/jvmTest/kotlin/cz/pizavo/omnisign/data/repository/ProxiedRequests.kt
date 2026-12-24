package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.ssl.TrustAllStrategy
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Each way OmniSign asks an `https` server through [proxy], for the specs that have to hold for all of
 * them. Every request is for [URL], whose host no DNS server knows, so nothing leaves the machine, and
 * has to end within [LIMIT_SECONDS]. The loaders take the fake's certificate only after
 * [trustEveryCertificate].
 *
 * @param proxy The fake every request goes through, which stands for the server as well.
 * @param logsIn Whether the loaders know alice's login for the proxy, with [PASSWORD].
 * @param timeoutMillis The timeout every loader gets, in milliseconds.
 * @param loginGuard The guard of the loader [timestamp] asks through.
 */
class ProxiedRequests(
	proxy: FakeTunnelProxy,
	logsIn: Boolean = false,
	private val timeoutMillis: Int = 5_000,
	loginGuard: ProxyLoginGuard = ProxyLoginGuard(),
) {

	private val factory = DssServiceFactory(
		mockk(relaxed = true),
		TrustedSourceRegistry(proxyLoginGuard = loginGuard),
		AiaFetchPolicy(allowPrivateAddresses = true),
	)

	private val settings = factory.configureProxy(
		HttpProxyConfig(
			proxy.host,
			proxy.port,
			username = "alice".takeIf { logsIn },
			runtimePassword = Sensitive(PASSWORD).takeIf { logsIn },
		)
	)

	private val requests: Map<String, () -> ByteArray> = run {
		val download = ProxyAuthDataLoader().apply {
			DssServiceFactory.applyTimeout(this, timeoutMillis)
			DssServiceFactory.applyProxy(this, settings)
		}
		val revocation = RevocationDataLoader(timeoutMillis).apply { DssServiceFactory.applyProxy(this, settings) }
		val issuers = AiaDataLoader(timeoutMillis, allowPrivateAddresses = true, proxy = settings)
		val publicIssuers =
			AiaDataLoader(timeoutMillis, allowPrivateAddresses = false, resolver = resolver(), proxy = settings)
		mapOf(
			"a trusted list" to { download.get(URL) },
			"a timestamp" to { download.post(URL, ByteArray(8)) },
			"a CRL" to { revocation.get(URL) },
			"an OCSP response" to { revocation.post(URL, ByteArray(8)) },
			"an issuer" to { issuers.get(URL) },
			"an issuer at a public address" to { publicIssuers.get(URL) },
		)
	}

	/** How many requests [outcomes] sends. */
	val size: Int = requests.size

	/** Send each request, one after another, and tell what it gave ([answered]) or the message it failed with. */
	fun outcomes(): Map<String, String> = requests.mapValues { (_, request) ->
		runCatching { limited(request) }.fold(::answered) { it.message ?: it.toString() }
	}

	/** Ask a timestamp server at [URL] for a timestamp. */
	fun timestamp(): TimestampBinary = limited {
		factory.buildTspSource(TimestampServerConfig(url = URL, timeout = timeoutMillis))
			.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
	}

	/** What [request] gives, or the exception it fails with, within [LIMIT_SECONDS]. */
	private fun <T> limited(request: () -> T): T =
		try {
			CompletableFuture.supplyAsync(request).get(LIMIT_SECONDS, TimeUnit.SECONDS)
		} catch (e: ExecutionException) {
			throw e.cause ?: e
		}

	companion object {
		/** What every request is for. */
		const val URL = "https://ca.test/file"

		/** The server of [URL], as an error names it. */
		const val SERVER = "ca.test:443"

		/** The password of the proxy's login. */
		const val PASSWORD = "s3cret"

		/** How long a request may take at most. */
		private const val LIMIT_SECONDS = 20L

		/** The outcome of a request that was answered with [body]. */
		fun answered(body: ByteArray): String = "answered with ${body.decodeToString()}"

		/**
		 * Have every loader built from now on trust any certificate, those with client settings of their own
		 * included, until the spec calls `unmockkObject(DssServiceFactory.Companion)`.
		 */
		fun trustEveryCertificate() {
			mockkObject(DssServiceFactory.Companion)
			every { DssServiceFactory.applyProxy(any(), any()) } answers {
				firstArg<CommonsDataLoader>().setTrustStrategy(TrustAllStrategy.INSTANCE)
				callOriginal()
			}
		}

		/** A resolver that gives the host of [URL] a public address and the proxy its own, and asks no DNS server. */
		private fun resolver() = mockk<DnsResolver> {
			every { resolve(any()) } answers {
				arrayOf(InetAddress.getByName(if (firstArg<String>() == "ca.test") "8.8.8.8" else "127.0.0.1"))
			}
		}
	}
}
