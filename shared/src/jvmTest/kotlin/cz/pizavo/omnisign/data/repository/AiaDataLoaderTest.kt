package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.hc.client5.http.DnsResolver
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the limits [AiaDataLoader] holds every download to, against an HTTP server on the
 * loopback interface: the schemes it fetches, the internal addresses it refuses unless allowed, the
 * body size it accepts, and the time it may take.
 *
 * The bodies that never end would hang a loader that drained them on close, so those tests wait for
 * the download on a thread of its own, for a limited time; see [within].
 */
class AiaDataLoaderTest : FunSpec({

	val issuer = ByteArray(ISSUER_BYTES) { it.toByte() }
	val issuerRequests = AtomicInteger()
	val handlers = Executors.newCachedThreadPool()
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		executor = handlers
		createContext("/issuer.cer") { exchange ->
			issuerRequests.incrementAndGet()
			exchange.sendResponseHeaders(200, issuer.size.toLong())
			exchange.responseBody.use { it.write(issuer) }
		}
		createContext("/declared-large") { exchange ->
			exchange.sendResponseHeaders(200, LARGE_BYTES.toLong())
			streamUntilClosed(exchange) { it.write(ByteArray(LARGE_BYTES)) }
		}
		createContext("/endless") { exchange ->
			exchange.sendResponseHeaders(200, 0)
			streamUntilClosed(exchange) { out ->
				while (true) {
					out.write(ByteArray(CHUNK_BYTES))
					Thread.sleep(CHUNK_INTERVAL_MILLIS)
				}
			}
		}
		createContext("/drip") { exchange ->
			exchange.sendResponseHeaders(200, 0)
			streamUntilClosed(exchange) { out ->
				while (true) {
					out.write(1)
					out.flush()
					Thread.sleep(DRIP_INTERVAL_MILLIS)
				}
			}
		}
		start()
	}
	val base = "http://127.0.0.1:${server.address.port}"

	afterSpec {
		server.stop(0)
		handlers.shutdownNow()
	}

	fun loader(allowPrivateAddresses: Boolean = true, timeoutMillis: Int = TIMEOUT_MILLIS) =
		AiaDataLoader(timeoutMillis, allowPrivateAddresses, maxResponseBytes = MAX_BYTES)

	test("an issuer is downloaded over http") {
		loader().get("$base/issuer.cer") shouldBe issuer
	}

	test("an internal address is refused before any request is sent when private addresses are not allowed") {
		val before = issuerRequests.get()

		val error = shouldThrow<DSSExternalResourceException> {
			loader(allowPrivateAddresses = false).get("$base/issuer.cer")
		}

		error.message shouldContain "no public address"
		issuerRequests.get() shouldBe before
	}

	test("a file URL is refused without being read") {
		val file = tempfile().apply { writeBytes(issuer) }

		val error = shouldThrow<DSSExternalResourceException> { loader().get(file.toURI().toString()) }

		error.message shouldContain "only over http and https"
	}

	test("ftp and ldap URLs are refused") {
		shouldThrow<DSSExternalResourceException> { loader().get("ftp://127.0.0.1/issuer.cer") }
		shouldThrow<DSSExternalResourceException> { loader().get("ldap://127.0.0.1/cn=Issuer?cACertificate;binary") }
	}

	test("a list of URLs skips the refused ones and downloads the first that answers") {
		val file = tempfile().apply { writeBytes(issuer) }

		val answer = loader().get(listOf(file.toURI().toString(), "$base/issuer.cer"))

		answer.urlString shouldBe "$base/issuer.cer"
		answer.data shouldBe issuer
	}

	test("a body declared larger than the cap is refused before it is read") {
		val error = shouldThrow<DSSExternalResourceException> {
			within(WAIT_LIMIT) { loader().get("$base/declared-large") }
		}

		error.message shouldContain "larger than $MAX_BYTES bytes"
	}

	test("a body that never ends is cut off at the cap") {
		val error = shouldThrow<DSSExternalResourceException> {
			within(WAIT_LIMIT) { loader().get("$base/endless") }
		}

		error.message shouldContain "larger than $MAX_BYTES bytes"
	}

	test("a server that sends a byte at a time is cut off when the download takes too long") {
		val error = shouldThrow<DSSExternalResourceException> {
			within(WAIT_LIMIT) { loader(timeoutMillis = DRIP_TIMEOUT_MILLIS).get("$base/drip") }
		}

		error.message shouldContain "took longer than $DRIP_TIMEOUT_MILLIS ms"
	}

	test("where internal addresses are not allowed, a public issuer is downloaded through a proxy on an internal one") {
		throughProxy(issuer) { proxy ->
			val proxied = AiaDataLoader(
				TIMEOUT_MILLIS,
				allowPrivateAddresses = false,
				maxResponseBytes = MAX_BYTES,
				resolver = OneLookupResolver("issuer.example", "8.8.8.8"),
			)

			proxied.get("http://issuer.example/issuer.cer") shouldBe issuer
			proxy.requests shouldBe listOf("GET http://issuer.example/issuer.cer HTTP/1.1")
		}
	}

	test("where internal addresses are not allowed, the proxy is not asked for an issuer that has one") {
		throughProxy(issuer) { proxy ->
			val proxied = AiaDataLoader(
				TIMEOUT_MILLIS,
				allowPrivateAddresses = false,
				maxResponseBytes = MAX_BYTES,
				resolver = OneLookupResolver("intranet.example", "127.0.0.2"),
			)

			val error = shouldThrow<DSSExternalResourceException> { proxied.get("http://intranet.example/issuer.cer") }

			error.message shouldContain "internal address"
			proxy.requests shouldBe emptyList()
		}
	}

	test("where internal addresses are not allowed, the proxy is not asked for an address in an old spelling") {
		throughProxy(issuer) { proxy ->
			for (host in listOf("012.0.0.1", "0177.0.0.1")) {
				val error = shouldThrow<DSSExternalResourceException> {
					AiaDataLoader(
						TIMEOUT_MILLIS,
						allowPrivateAddresses = false,
						resolver = OneLookupResolver("issuer.example", "8.8.8.8"),
					).get("http://$host/issuer.cer")
				}

				error.message shouldContain "$host is not written in the usual form"
			}
			proxy.requests shouldBe emptyList()
		}
	}

	test("where internal addresses are not allowed, the proxy is not asked for a redirect to an old spelling") {
		FakeHttpProxy(location = "http://0177.0.0.1/issuer.cer").use { proxy ->
			val proxied = AiaDataLoader(
				TIMEOUT_MILLIS,
				allowPrivateAddresses = false,
				resolver = OneLookupResolver("issuer.example", "8.8.8.8"),
				proxy = ProxyConfig().apply {
					httpProperties = ProxyProperties().apply {
						host = proxy.host
						port = proxy.port
					}
				},
			)

			val error = shouldThrow<DSSExternalResourceException> { proxied.get("http://issuer.example/issuer.cer") }

			error.message shouldContain "0177.0.0.1 is not written in the usual form"
			proxy.requests shouldBe listOf("GET http://issuer.example/issuer.cer HTTP/1.1")
		}
	}

	test("where internal addresses are not allowed, a public issuer goes through the configured proxy, not the JVM's") {
		throughProxy(issuer) { jvmProxy ->
			FakeHttpProxy(body = issuer, credentials = "aia-user:aia-secret").use { proxy ->
				val configured = ProxyProperties().apply {
					host = proxy.host
					port = proxy.port
					user = "aia-user"
					setPassword("aia-secret".toCharArray())
				}
				val proxied = AiaDataLoader(
					TIMEOUT_MILLIS,
					allowPrivateAddresses = false,
					maxResponseBytes = MAX_BYTES,
					resolver = OneLookupResolver("issuer.example", "8.8.8.8"),
					proxy = ProxyConfig().apply { httpProperties = configured },
				)

				proxied.get("http://issuer.example/issuer.cer") shouldBe issuer
				proxy.requests shouldBe listOf("GET http://issuer.example/issuer.cer HTTP/1.1")
				proxy.authorizations shouldBe listOf("Basic ${Base64.encode("aia-user:aia-secret".encodeToByteArray())}")
				jvmProxy.requests shouldBe emptyList()
			}
		}
	}

	test("nothing can be posted") {
		shouldThrow<UnsupportedOperationException> { loader().post("$base/issuer.cer", byteArrayOf(1)) }
	}
}) {
	companion object {

		/** Size of the issuer the server hands out. */
		private const val ISSUER_BYTES = 1_500

		/** Body cap of the loaders under test, small enough for the tests to cross it quickly. */
		private const val MAX_BYTES = 16 * 1024

		/** Body size the `/declared-large` endpoint announces and sends. */
		private const val LARGE_BYTES = 4 * MAX_BYTES

		/** Size of each write of the `/endless` endpoint. */
		private const val CHUNK_BYTES = 4 * 1024

		/**
		 * Pause between the writes of the `/endless` endpoint. A working loader reaches the cap after a
		 * few writes; a broken one reads on until the test gives up, and the pause keeps what it reads
		 * meanwhile, which HttpClient logs at debug level, to a few megabytes.
		 */
		private const val CHUNK_INTERVAL_MILLIS = 20L

		/** Time limit of the loaders under test, unless a test sets its own. */
		private const val TIMEOUT_MILLIS = 5_000

		/** Time limit for the `/drip` test, well under the time the server would keep sending. */
		private const val DRIP_TIMEOUT_MILLIS = 1_000

		/** Pause between the bytes of the `/drip` endpoint, shorter than any read timeout under test. */
		private const val DRIP_INTERVAL_MILLIS = 100L

		/** How long a test waits for a download that a working loader ends within about a second. */
		private val WAIT_LIMIT = 15.seconds

		/**
		 * Write the body of [exchange] with [write] until the client goes away, which surfaces as an
		 * [IOException] from the stream, or the server stops, then close the exchange.
		 */
		private fun streamUntilClosed(exchange: HttpExchange, write: (java.io.OutputStream) -> Unit) {
			try {
				exchange.responseBody.use(write)
			} catch (_: IOException) {
			} catch (_: InterruptedException) {
			} finally {
				exchange.close()
			}
		}

		/**
		 * Run [download] on a thread of its own and wait for it at most [limit], passing on what it
		 * returns or throws.
		 *
		 * A download stuck reading a socket ignores both interruption and Kotest's test timeout, so a
		 * test that called a broken loader directly would hang the whole run. Through this it fails
		 * with a [TimeoutException] instead, and the stuck daemon thread ends when the server stops.
		 */
		private fun <T> within(limit: Duration, download: () -> T): T =
			try {
				CompletableFuture.supplyAsync(download).get(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)
			} catch (e: ExecutionException) {
				throw e.cause ?: e
			}

		/**
		 * Run [block] with a [FakeHttpProxy] that answers with [body] as the JVM's proxy for every
		 * URL, as the operating system's settings or the proxy properties would name it, and restore
		 * the JVM's own proxy selector after it.
		 */
		private fun throughProxy(body: ByteArray, block: (FakeHttpProxy) -> Unit) {
			val previous = ProxySelector.getDefault()
			FakeHttpProxy(body = body).use { proxy ->
				try {
					ProxySelector.setDefault(PublicTargetRoutePlannerTest.SingleProxy(proxy.host, proxy.port))
					block(proxy)
				} finally {
					ProxySelector.setDefault(previous)
				}
			}
		}
	}

	/**
	 * A [DnsResolver] that resolves [host] to [address] once and a loopback address to itself, and fails
	 * for any other host, without asking DNS, so that no fault leads a spec beyond the loopback interface.
	 *
	 * A loader that judges a download's target before sending it through a proxy looks the target up
	 * once. One that went on to connect to the target directly would look it up again, and fails
	 * then, rather than connecting to the public address it was given.
	 */
	private class OneLookupResolver(private val host: String, private val address: String) : DnsResolver {

		private val answered = AtomicBoolean()

		/** [address] the first time [host] is asked for, or the loopback address [name] is. */
		override fun resolve(name: String): Array<InetAddress> = when {
			name == host && !answered.getAndSet(true) -> arrayOf(InetAddress.getByName(address))
			name == "127.0.0.1" -> arrayOf(InetAddress.ofLiteral(name))
			else -> throw UnknownHostException(name)
		}

		/** [name] itself. */
		override fun resolveCanonicalHostname(name: String): String = name
	}
}
