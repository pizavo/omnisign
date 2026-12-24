package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.repository.DssServiceFactoryTest.Companion.certificateWithCaIssuers
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.apache.hc.client5.http.DnsResolver
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Verifies the limits [AiaDataLoader] holds every download to, against an HTTP server on the
 * loopback interface: the schemes it fetches, the internal addresses it refuses unless allowed, the
 * body size it accepts, and the time it may take, whatever it waits for. The tests after them verify what
 * one loader, which serves one operation, does over several downloads: it asks a silent server once,
 * counted by a [SilentServer], and an address once, and stops when its [AiaDownloadBudget] is spent.
 *
 * The bodies that never end would hang a loader that drained them on close, so those tests wait for
 * the download on a thread of its own, for a limited time; see [within].
 */
class AiaDataLoaderTest : FunSpec({

	val issuer = ByteArray(ISSUER_BYTES) { it.toByte() }
	val issuerRequests = AtomicInteger()
	val missingRequests = CopyOnWriteArrayList<String>()
	val hops = CopyOnWriteArrayList<Int>()
	val dripping = AtomicInteger()
	val handlers = Executors.newCachedThreadPool()
	val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		executor = handlers
		createContext("/issuer.cer") { exchange ->
			issuerRequests.incrementAndGet()
			exchange.sendResponseHeaders(200, issuer.size.toLong())
			exchange.responseBody.use { it.write(issuer) }
		}
		createContext("/missing/") { exchange ->
			missingRequests += "${exchange.requestURI}"
			exchange.sendResponseHeaders(404, -1)
			exchange.close()
		}
		createContext("/moved/") { exchange ->
			val port = exchange.requestURI.path.split('/')[2]
			exchange.responseHeaders.add("Location", "http://127.0.0.1:$port/issuer.cer")
			exchange.sendResponseHeaders(302, -1)
			exchange.close()
		}
		createContext("/broken") { exchange -> exchange.close() }
		createContext("/hops/") { exchange ->
			val left = exchange.requestURI.path.substringAfterLast('/').toInt()
			hops += left
			if (left > 0) exchange.responseHeaders.add("Location", "/hops/${left - 1}")
			exchange.sendResponseHeaders(if (left > 0) 302 else 200, if (left > 0) -1 else issuer.size.toLong())
			exchange.responseBody.use { if (left == 0) it.write(issuer) }
		}
		createContext("/busy") { exchange ->
			exchange.responseHeaders.add("Retry-After", "3600")
			exchange.sendResponseHeaders(503, -1)
			exchange.close()
		}
		createContext("/late-and-busy") { exchange ->
			Thread.sleep(LATE_MILLIS)
			exchange.responseHeaders.add("Retry-After", "1")
			exchange.sendResponseHeaders(503, -1)
			exchange.close()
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
			dripping.incrementAndGet()
			exchange.sendResponseHeaders(200, 0)
			streamUntilClosed(exchange) { out ->
				while (true) {
					out.write(1)
					out.flush()
					Thread.sleep(DRIP_INTERVAL_MILLIS)
				}
			}
			dripping.decrementAndGet()
		}
		start()
	}
	val base = "http://127.0.0.1:${server.address.port}"

	afterSpec {
		server.stop(0)
		handlers.shutdownNow()
	}

	fun loader(
		allowPrivateAddresses: Boolean = true,
		timeoutMillis: Int = TIMEOUT_MILLIS,
		budget: AiaDownloadBudget = AiaDownloadBudget(),
	) = AiaDataLoader(timeoutMillis, allowPrivateAddresses, maxResponseBytes = MAX_BYTES, budget = budget)

	/** The error [download] fails with, which it has to do within [WAIT_LIMIT]. */
	fun failureOf(download: () -> Any?): String =
		shouldThrow<DSSExternalResourceException> { within(WAIT_LIMIT) { download() } }.message.orEmpty()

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

	test("a server that asks for an hour's pause before another try is not asked again") {
		failureOf { loader(timeoutMillis = RETRY_TIMEOUT_MILLIS).get("$base/busy") } shouldContain
			"HTTP status code : 503"
	}

	test("a download that is given up on closes its connection and ends its thread soon after") {
		eventually(ACCEPT_GRACE) { dripping.get() shouldBe 0 }
		val before = downloadThreads()
		val failure = CompletableFuture.supplyAsync {
			failureOf { loader(timeoutMillis = DRIP_TIMEOUT_MILLIS).get("$base/drip") }
		}
		eventually(ACCEPT_GRACE) {
			dripping.get() shouldBe 1
			downloadThreads() - before shouldHaveSize 1
		}

		failure.get(WAIT_LIMIT.inWholeMilliseconds, TimeUnit.MILLISECONDS) shouldContain "took longer"

		eventually(ACCEPT_GRACE) {
			dripping.get() shouldBe 0
			(downloadThreads() - before).shouldBeEmpty()
		}
	}

	test("a download that is given up on during the pause before another try ends its thread soon after") {
		val before = downloadThreads()
		val failure = CompletableFuture.supplyAsync {
			failureOf { loader(timeoutMillis = RETRY_TIMEOUT_MILLIS).get("$base/late-and-busy") }
		}
		eventually(ACCEPT_GRACE) { downloadThreads() - before shouldHaveSize 1 }

		failure.get(WAIT_LIMIT.inWholeMilliseconds, TimeUnit.MILLISECONDS) shouldContain "took longer"

		eventually(ACCEPT_GRACE) { (downloadThreads() - before).shouldBeEmpty() }
	}

	test("a name lookup that does not end is given up on when the time is over") {
		StuckResolver().use { stuck ->
			val loader = AiaDataLoader(SHORT_TIMEOUT_MILLIS, allowPrivateAddresses = false, resolver = stuck)

			failureOf { loader.get("http://stuck.example/issuer.cer") } shouldContain
				"took longer than $SHORT_TIMEOUT_MILLIS ms"
			stuck.lookups.get() shouldBe 1
		}
	}

	test("a server that does not answer the TLS handshake gets five seconds of a longer timeout, and only once") {
		SilentServer().use { silent ->
			val url = silent.url.replace("http:", "https:")
			val loader = loader(timeoutMillis = 60_000)

			measureTime { failureOf { loader.get("$url/1.cer") } } shouldBeLessThan 10.seconds
			failureOf { loader.get("$url/2.cer") } shouldContain SKIPPED
		}
	}

	test("a server that breaks off one answer is asked for another address") {
		val loader = loader()
		failureOf { loader.get("$base/broken") } shouldNotContain SKIPPED

		loader.get("$base/issuer.cer") shouldBe issuer
	}

	test("a finished download leaves no connection open") {
		ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listening ->
			val closed = CompletableFuture<Boolean>()
			thread(isDaemon = true) {
				listening.accept().use { connection ->
					val requests = connection.getInputStream().bufferedReader()
					generateSequence { requests.readLine() }.takeWhile { it.isNotEmpty() }.count()
					connection.getOutputStream().apply {
						write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".encodeToByteArray())
						flush()
					}
					closed.complete(requests.read() == -1)
				}
			}

			loader().get("http://127.0.0.1:${listening.localPort}/issuer.cer") shouldBe "ok".encodeToByteArray()

			closed.get(ACCEPT_GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS) shouldBe true
		}
	}

	test("a server that never answers is asked once, however many of its addresses a certificate names") {
		SilentServer().use { silent ->
			val source = BoundedAiaSource(loader(timeoutMillis = SHORT_TIMEOUT_MILLIS), maxAddresses = 12)
			val certificate = certificateWithCaIssuers(*Array(12) { "${silent.url}/$it.cer" })

			within(WAIT_LIMIT) { source.getCertificatesByAIA(certificate) }.shouldBeEmpty()

			eventually(ACCEPT_GRACE) { silent.accepted shouldBe 1 }
		}
	}

	test("a server that sends a byte at a time is not asked for another address") {
		val loader = loader(timeoutMillis = SHORT_TIMEOUT_MILLIS)
		failureOf { loader.get("$base/drip") } shouldContain "took longer"

		failureOf { loader.get("$base/issuer.cer") } shouldContain SKIPPED
	}

	test("a server that refused the connection is not asked again, even when it is back") {
		val port = unusedPort()
		val loader = loader()
		failureOf { loader.get("http://127.0.0.1:$port/1.cer") } shouldNotContain SKIPPED

		SilentServer(port).use { back ->
			failureOf { loader.get("http://127.0.0.1:$port/2.cer") } shouldContain SKIPPED
			back.accepted shouldBe 0
		}
	}

	test("a redirect is not followed to a server that did not answer, and the server that sent it is asked on") {
		SilentServer().use { silent ->
			val port = silent.url.substringAfterLast(':')
			val loader = loader(timeoutMillis = SHORT_TIMEOUT_MILLIS)
			failureOf { loader.get("$base/moved/$port/1.cer") } shouldContain UNANSWERED

			failureOf { loader.get("$base/moved/$port/2.cer") } shouldContain "${silent.url} is skipped"
			loader.get("$base/issuer.cer") shouldBe issuer
			eventually(ACCEPT_GRACE) { silent.accepted shouldBe 1 }
		}
	}

	test("five redirects are followed for one address, and no more") {
		loader().get("$base/hops/5") shouldBe issuer
		hops shouldContainExactly listOf(5, 4, 3, 2, 1, 0)
		hops.clear()

		failureOf { loader().get("$base/hops/60") } shouldContain "Maximum redirects (5) exceeded"
		hops shouldContainExactly listOf(60, 59, 58, 57, 56, 55)
	}

	test("a server is the same one with its default port written out, and a skipped address does not count") {
		val lookups = AtomicInteger()
		val unknown = object : DnsResolver {
			override fun resolve(name: String): Array<InetAddress> {
				lookups.incrementAndGet()
				throw UnknownHostException(name)
			}

			override fun resolveCanonicalHostname(name: String): String = name
		}
		val loader = AiaDataLoader(
			TIMEOUT_MILLIS,
			allowPrivateAddresses = false,
			resolver = unknown,
			budget = AiaDownloadBudget(maxAddresses = 2),
		)
		failureOf { loader.get("http://gone.example/1.cer") }

		failureOf { loader.get("http://gone.example:80/2.cer") } shouldContain "http://gone.example:80 is skipped"
		failureOf { loader.get("http://gone.example/3.cer") } shouldContain "http://gone.example:80 is skipped"
		lookups.get() shouldBe 1
		failureOf { loader.get("http://other.example/4.cer") }
		lookups.get() shouldBe 2
		failureOf { loader.get("http://third.example/5.cer") } shouldContain "2 addresses were asked"
	}

	test("servers that never answer hold one loader up for the time of its budget together") {
		val silent = List(5) { SilentServer() }
		try {
			val loader = loader(
				timeoutMillis = SHORT_TIMEOUT_MILLIS,
				budget = AiaDownloadBudget(maxTime = (SHORT_TIMEOUT_MILLIS * 3 / 2).milliseconds),
			)

			val reasons = silent.map { failureOf { loader.get("${it.url}/issuer.cer") } }

			reasons.first() shouldContain UNANSWERED
			reasons[1] shouldContain "took longer than"
			reasons[1] shouldNotContain "than $SHORT_TIMEOUT_MILLIS ms"
			reasons.drop(2).forEach { it shouldContain "the downloads took" }
			silent.drop(2).forEach { it.accepted shouldBe 0 }
		} finally {
			silent.forEach { it.close() }
		}
	}

	test("an address is asked once by one loader, whether it answers or not, and again by the next") {
		val before = issuerRequests.get()
		val loader = loader()

		repeat(3) {
			loader.get("$base/issuer.cer") shouldBe issuer
			failureOf { loader.get("$base/missing/1.cer") } shouldContain "404"
		}

		issuerRequests.get() shouldBe before + 1
		missingRequests shouldContainExactly listOf("/missing/1.cer")
		loader().get("$base/issuer.cer") shouldBe issuer
		issuerRequests.get() shouldBe before + 2
	}

	test("a download ends when the thread that waits for it is interrupted, which it stays") {
		SilentServer().use { silent ->
			val interrupted = CompletableFuture<Pair<String?, Boolean>>()
			val waiting = thread(isDaemon = true) {
				val outcome = runCatching { loader(timeoutMillis = 60_000).get("${silent.url}/issuer.cer") }
				interrupted.complete(outcome.exceptionOrNull()?.message to Thread.currentThread().isInterrupted)
			}
			eventually(ACCEPT_GRACE) { silent.accepted shouldBe 1 }

			waiting.interrupt()

			val (reason, stillInterrupted) = interrupted.get(ACCEPT_GRACE.inWholeMilliseconds, TimeUnit.MILLISECONDS)
			reason.orEmpty() shouldContain "the operation was cancelled"
			stillInterrupted shouldBe true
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

		/** Time limit for the tests that wait for it to pass, long enough for a loopback connection. */
		private const val SHORT_TIMEOUT_MILLIS = 600

		/**
		 * What the message of a download from a [SilentServer] says, with a limit of [SHORT_TIMEOUT_MILLIS]: that the
		 * time for the download is over, or that the wait for an answer is. Both are as long, and the wait for the
		 * answer begins a moment later, but it ends first where the system wakes a waiting thread late.
		 */
		private val UNANSWERED = Regex("took longer than $SHORT_TIMEOUT_MILLIS ms|Read timed out")

		/** Time limit for the tests with a busy server, longer than the second `/late-and-busy` asks to wait. */
		private const val RETRY_TIMEOUT_MILLIS = 1_500

		/** How long `/late-and-busy` takes to answer, so that the time is over during the pause it asks for. */
		private const val LATE_MILLIS = 800L

		/** What the message of an address says that was not asked, as its server did not answer before. */
		private const val SKIPPED = "did not answer in time earlier in this operation"

		/**
		 * How long a [SilentServer]'s accepting thread may take to count a connection, and the thread and the
		 * connection of a download to start or to end.
		 */
		private val ACCEPT_GRACE = 5.seconds

		/** The threads that are downloading an issuer now. */
		private fun downloadThreads(): Set<Thread> =
			Thread.getAllStackTraces().keys.filter { it.name == "aia-download" }.toSet()

		/** A port of the loopback interface nothing listens on, so that it refuses a connection. */
		private fun unusedPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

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
	 * A [DnsResolver] whose lookups end only when it is closed, whatever becomes of the download or the
	 * thread, as those of the operating system do while a name server does not answer.
	 */
	private class StuckResolver : DnsResolver, AutoCloseable {

		private val closed = AtomicBoolean()

		/** How many lookups have begun. */
		val lookups = AtomicInteger()

		/** Fails once the resolver is closed, and not before. */
		override fun resolve(name: String): Array<InetAddress> {
			lookups.incrementAndGet()
			while (!closed.get()) {
				LockSupport.parkNanos(10_000_000)
				Thread.interrupted()
			}
			throw UnknownHostException(name)
		}

		/** [name] itself. */
		override fun resolveCanonicalHostname(name: String): String = name

		override fun close() = closed.set(true)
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
