package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.data.repository.FakeTunnelProxy.Answer
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.apache.hc.client5.http.SystemDefaultDnsResolver
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

/**
 * Verifies that an [OutboundHttpClient] sends a request through the proxy by the rules of the DSS loaders, takes an
 * answer from the server alone, shows the proxy nothing of an `http` request, sends nothing twice, says when it was
 * the proxy that failed, ends a request once the time for the whole of it has passed, and gives up an answer that
 * is too large.
 *
 * The proxy is a [FakeTunnelProxy] on the loopback interface, which stands for every server behind it too. The names
 * end in `.test`, which no DNS server knows, so nothing leaves the machine.
 */
class OutboundHttpClientTest : FunSpec({

	beforeSpec { ProxiedRequests.trustEveryCertificate() }
	afterSpec { unmockkObject(DssServiceFactory.Companion) }

	/** The settings of [proxy], with the login of `alice` and [password] when there is one. */
	fun settings(proxy: FakeTunnelProxy, password: String? = null, bypassHosts: List<String> = emptyList()) =
		HttpProxyConfig(
			host = proxy.host,
			port = proxy.port,
			username = password?.let { "alice" },
			bypassHosts = bypassHosts,
			runtimePassword = password?.let(::Sensitive),
		)

	/** A client whose requests go through [proxy], and, without one, through the proxy [selector] names. */
	fun client(proxy: HttpProxyConfig?, selector: ProxySelector? = null) =
		OutboundHttpClient(proxy, ProxyLoginGuard(), proxySelector = { selector })

	/** A `POST` of [SECRET] to [url], which carries [SECRET] in a header as well. */
	fun post(url: String = URL, responseTimeoutMillis: Int = PATIENCE_MS) = OutboundHttpRequest(
		method = "POST",
		url = url,
		headers = listOf("Authorization" to "Bearer $SECRET", "Content-Type" to "text/plain"),
		body = SECRET.encodeToByteArray(),
		connectTimeoutMillis = PATIENCE_MS,
		responseTimeoutMillis = responseTimeoutMillis,
	)

	/** A `GET` of [url]. */
	fun get(url: String, followsRedirects: Boolean = false) = OutboundHttpRequest(
		method = "GET",
		url = url,
		connectTimeoutMillis = PATIENCE_MS,
		responseTimeoutMillis = PATIENCE_MS,
		followsRedirects = followsRedirects,
	)

	/** A call for [url] that takes no answer whose body holds more than [MAX_BODY] bytes. */
	fun callWithSmallLimit(url: String) =
		OutboundHttpCall(get(url), null, ProxyLoginGuard(), { null }, maxBodyBytes = MAX_BODY)

	/** What [work] gives or fails with, within [LIMIT_SECONDS]. */
	fun <T> limited(work: () -> T): T = try {
		CompletableFuture.supplyAsync(work).get(LIMIT_SECONDS, TimeUnit.SECONDS)
	} catch (e: ExecutionException) {
		throw e.cause ?: e
	}

	/** Execute this call, for no longer than [LIMIT_SECONDS]. */
	fun OutboundHttpCall.answer(): OutboundHttpResponse = limited { execute() }

	/** What becomes of [call], which runs on another thread. */
	fun outcomeOf(call: OutboundHttpCall): CompletableFuture<Result<OutboundHttpResponse>> =
		CompletableFuture.supplyAsync { runCatching { call.execute() } }

	/** How this call fails because of its proxy. */
	fun OutboundHttpCall.proxyFailure(): OutboundProxyException = shouldThrow { answer() }

	/** The request line of each request [proxy] received, marked when it came through a tunnel. */
	fun linesAt(proxy: FakeTunnelProxy): List<String> =
		proxy.requests.map { if (it.inTunnel) "in the tunnel: ${it.line}" else it.line }

	/** A selector that sends every request to [proxy]. */
	fun selectorOf(proxy: FakeTunnelProxy) = object : ProxySelector() {
		override fun select(uri: URI): List<Proxy> =
			listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.host, proxy.port)))

		override fun connectFailed(uri: URI, address: SocketAddress, e: IOException) = Unit
	}

	/**
	 * Run [block] with the port of an `http` server that answers every request with [status] and [headers], and what
	 * it received so far: the headers and the body of each request.
	 */
	fun withServer(
		status: Int = 200,
		headers: Map<String, String> = emptyMap(),
		block: (port: Int, received: List<Pair<Headers, String>>) -> Unit,
	) {
		val received = CopyOnWriteArrayList<Pair<Headers, String>>()
		val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
		server.createContext("/") { exchange ->
			received += exchange.requestHeaders to exchange.requestBody.readBytes().decodeToString()
			headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
			exchange.sendResponseHeaders(status, "answer".length.toLong())
			exchange.responseBody.use { it.write("answer".encodeToByteArray()) }
		}
		server.start()
		try {
			block(server.address.port, received)
		} finally {
			server.stop(0)
		}
	}

	test("sends the request through a tunnel of the proxy, which sees nothing of it but the server's name") {
		val server = Answer("401 Denied", listOf("X-Reason: a", "X-Reason: b"), "refused".encodeToByteArray())
		FakeTunnelProxy(listOf(null), server = server).use { proxy ->
			val answer = client(settings(proxy)).newCall(post()).answer()

			answer.status shouldBe 401
			answer.reason shouldBe "Denied"
			answer.headers.filter { it.first == "X-Reason" }.map { it.second } shouldContainExactly listOf("a", "b")
			answer.body.decodeToString() shouldBe "refused"
			linesAt(proxy) shouldContainExactly
					listOf("CONNECT idp.test:443 HTTP/1.1", "in the tunnel: POST /token?tenant=a%2Fb HTTP/1.1")
			proxy.requests.map { it.authorization } shouldContainExactly listOf(null, "Bearer $SECRET")
		}
	}

	test("escapes what a URL may not hold but an address in a configuration may, and nothing twice") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			val url = "https://idp.test/a b/token?tenant=a|b&scope={c}&part=100%&escaped=%7C%7c"

			client(settings(proxy)).newCall(post(url)).answer().status shouldBe 200

			linesAt(proxy).last() shouldBe "in the tunnel: " +
					"POST /a%20b/token?tenant=a%7Cb&scope=%7Bc%7D&part=100%25&escaped=%7C%7c HTTP/1.1"
		}
	}

	test("leaves the interface in a server's IPv6 address as it is, and escapes only what follows the address") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			val addresses = listOf("[fe80::1%eth0]", "[fe80::1%25eth0]")

			addresses.forEach { address ->
				val call = client(settings(proxy)).newCall(get("https://$address?tenant=a|b"))

				shouldThrow<IOException> { call.answer() }
			}

			linesAt(proxy) shouldBe addresses.map { "CONNECT $it:443 HTTP/1.1" }
		}
	}

	test("takes the proxy the selector names when the configuration sets none") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			client(proxy = null, selectorOf(proxy)).newCall(post()).answer().status shouldBe 200

			linesAt(proxy).first() shouldBe "CONNECT idp.test:443 HTTP/1.1"
		}
	}

	test("logs in to the proxy, and withholds a login the proxy refused from the next request") {
		FakeTunnelProxy(listOf(null), credentials = "alice:$SECRET").use { proxy ->
			client(settings(proxy, SECRET)).newCall(post()).answer().status shouldBe 200

			val outdated = client(settings(proxy, "outdated"))
			val before = proxy.requests.size
			repeat(2) {
				outdated.newCall(post()).proxyFailure().message.shouldNotBeNull().run {
					shouldStartWith("The proxy ${proxy.host}:${proxy.port} refused the username and password of ")
					shouldNotContain("outdated")
				}
			}
			proxy.requests.drop(before).count { it.proxyAuthorization != null } shouldBe 1
			proxy.requests.drop(before).none { it.inTunnel } shouldBe true
		}
	}

	test("shares the guard of refused logins with the other loaders") {
		FakeTunnelProxy(listOf(null), credentials = "alice:$SECRET").use { proxy ->
			val guard = ProxyLoginGuard()
			val outdated = settings(proxy, "outdated")
			OutboundHttpClient(outdated, guard).newCall(post()).proxyFailure()
			val before = proxy.requests.size

			val loader = ProxyAuthDataLoader(loginGuard = guard).apply {
				DssServiceFactory.applyProxy(this, DssServiceFactory.proxySettings(outdated, outdated.runtimePassword))
			}
			runCatching { limited { loader.get("https://ca.test/file") } }.isFailure shouldBe true

			proxy.requests.drop(before).map { it.proxyAuthorization }.filterNotNull().shouldBeEmpty()
		}
	}

	test("takes nothing of the proxy for the server's answer, and says that the proxy failed") {
		val page = "a page that says $SECRET".encodeToByteArray()
		val nobody = ServerSocket(0).use { it.localPort }
		val opened = "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nforged".encodeToByteArray()
		mapOf(
			FakeTunnelProxy(listOf(Answer("403 Forbidden", body = page))) to
					"did not open a connection to idp.test:443",
			FakeTunnelProxy(listOf(Answer("302 Found", listOf("Location: https://login.test/")))) to
					"did not open a connection to idp.test:443",
			FakeTunnelProxy(listOf(Answer("407 Login", listOf("Proxy-Authenticate: Basic realm=\"p\"")))) to
					"did not open a connection to idp.test:443",
			FakeTunnelProxy(listOf(null), behind = opened) to "answered in the place of idp.test:443",
			FakeTunnelProxy(listOf(null), breaksWith = "no HTTP\r\n\r\n".encodeToByteArray()) to "gave no valid answer",
			FakeTunnelProxy(listOf(null), breaksWith = ByteArray(0)) to "gave no valid answer",
			FakeTunnelProxy(listOf(null), isSilent = true) to "did not answer in time",
		).forEach { (proxy, reason) ->
			withClue(reason) {
				proxy.use {
					val failure = client(settings(proxy)).newCall(post(responseTimeoutMillis = SHORT_MS)).proxyFailure()

					failure.message shouldStartWith "The proxy ${proxy.host}:${proxy.port} $reason"
					failure.message shouldNotContain SECRET
					linesAt(proxy) shouldContainExactly listOf("CONNECT idp.test:443 HTTP/1.1")
				}
			}
		}
		client(HttpProxyConfig("127.0.0.1", nobody)).newCall(post()).proxyFailure().message shouldStartWith
				"The proxy 127.0.0.1:$nobody could not be reached: "
	}

	test("sends no request for an http URL through a proxy, not even its name") {
		FakeTunnelProxy(listOf(null), http = Answer("200 OK", body = "forged".encodeToByteArray())).use { proxy ->
			listOf(client(settings(proxy)), client(proxy = null, selectorOf(proxy))).forEach { client ->
				client.newCall(post("http://idp.test/token")).proxyFailure().message shouldBe
						"A request to idp.test:80 was not sent, because over http the proxy " +
						"${proxy.host}:${proxy.port} could read it and write its answer. Use an https address, or " +
						"have this host reached without the proxy"
			}
			proxy.requests.shouldBeEmpty()
		}
	}

	test("nor when a server reached without the proxy redirects there") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			withServer(status = 302, headers = mapOf("Location" to "http://idp.test/keys")) { port, received ->
				val client = client(settings(proxy, bypassHosts = listOf("127.0.0.1")))

				client.newCall(get("http://127.0.0.1:$port/keys", followsRedirects = true)).proxyFailure()

				received.size shouldBe 1
				proxy.requests.shouldBeEmpty()
			}
		}
	}

	test("reaches a host the configuration excludes directly, and sends the request to the letter") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			withServer(headers = mapOf("Set-Cookie" to "a=b", "Content-Encoding" to "gzip")) { port, received ->
				val client = client(settings(proxy, bypassHosts = listOf("127.0.0.1")))

				val answer = client.newCall(post("http://127.0.0.1:$port/token")).answer()

				answer.body.decodeToString() shouldBe "answer"
				answer.headers.map { it.first.lowercase() } shouldContain "content-encoding"
				val (headers, body) = received.single()
				body shouldBe SECRET
				headers["Content-Type"].shouldNotBeNull() shouldContainExactly listOf("text/plain")
				headers["Content-Length"].shouldNotBeNull() shouldContainExactly listOf("${SECRET.length}")
				headers["Accept-Encoding"].shouldBeNull()
				headers["Upgrade"].shouldBeNull()
				proxy.requests.shouldBeEmpty()
			}
		}
	}

	test("sends a request once, whatever becomes of it") {
		mapOf(
			"told to come back" to FakeTunnelProxy(listOf(null), server = Answer("503 Busy", listOf("Retry-After: 0"))),
			"asked for less" to FakeTunnelProxy(listOf(null), server = Answer("429 Slow", listOf("Retry-After: 0"))),
			"asked to go on" to FakeTunnelProxy(listOf(null), server = Answer("307 Moved", listOf("Location: /new"))),
			"left without an answer" to FakeTunnelProxy(listOf(null), onTunnel = Socket::close),
		).forEach { (outcome, proxy) ->
			withClue(outcome) {
				proxy.use {
					runCatching { client(settings(proxy)).newCall(post()).answer() }

					linesAt(proxy).count { it.startsWith("CONNECT") } shouldBe 1
				}
			}
		}
	}

	test("hands a redirect over as the answer, or follows it when the request asks for that") {
		withServer { target, reached ->
			withServer(status = 302, headers = mapOf("Location" to "http://127.0.0.1:$target/keys")) { port, _ ->
				val client = client(proxy = null)

				client.newCall(get("http://127.0.0.1:$port/keys")).answer().status shouldBe 302
				reached.size shouldBe 0
				client.newCall(get("http://127.0.0.1:$port/keys", followsRedirects = true)).answer().status shouldBe 200
				reached.size shouldBe 1
			}
		}
	}

	test("blames the server, not the proxy, for a server that stays silent behind the tunnel") {
		FakeTunnelProxy(listOf(null), onTunnel = ::waitForTheClientToClose).use { proxy ->
			val call = client(settings(proxy)).newCall(post(responseTimeoutMillis = SHORT_MS))

			val failure = shouldThrow<IOException> { call.answer() }

			failure.shouldNotBeInstanceOf<OutboundProxyException>()
			failure.shouldBeInstanceOf<SocketTimeoutException>()
		}
	}

	test("gives each step of a request the time the request allows it") {
		client(proxy = null).newCall(
			OutboundHttpRequest("GET", URL, connectTimeoutMillis = 1_234, responseTimeoutMillis = 5_678)
		)

		verify {
			DssServiceFactory.applyProxy(
				match {
					it.timeoutConnection == 1_234 && it.timeoutConnectionRequest == 1_234 &&
							it.timeoutResponse == 5_678 && it.timeoutSocket == 5_678
				},
				any(),
			)
		}
	}

	test("waits for a TLS handshake no longer than for any other answer") {
		ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
			val call = client(proxy = null)
				.newCall(post("https://127.0.0.1:${silent.localPort}/token", responseTimeoutMillis = SHORT_MS))

			measureTime { shouldThrow<SocketTimeoutException> { call.answer() } } shouldBeLessThan
					(PATIENCE_MS / 2).milliseconds
		}
	}

	test("closes its connection once it has the answer, also when the server would keep it open") {
		ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
			val rest = CompletableFuture.supplyAsync {
				server.accept().use { connection ->
					connection.soTimeout = PATIENCE_MS
					val lines = connection.getInputStream().bufferedReader()
					while (!lines.readLine().isNullOrEmpty()) Unit
					val answer = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
					connection.getOutputStream().write(answer.encodeToByteArray())
					lines.read()
				}
			}

			client(proxy = null).newCall(get("http://127.0.0.1:${server.localPort}/keys")).answer().status shouldBe 200

			rest.get(LIMIT_SECONDS, TimeUnit.SECONDS) shouldBe -1
		}
	}

	test("a call that is cancelled ends, and blames a proxy that has not answered yet") {
		FakeTunnelProxy(listOf(null), isSilent = true).use { proxy ->
			val call = client(settings(proxy)).newCall(post())
			val outcome = outcomeOf(call)
			limited { while (proxy.requests.isEmpty()) Thread.sleep(1) }

			val blamed = call.cancel().shouldNotBeNull()

			blamed.message shouldBe "The proxy ${proxy.host}:${proxy.port} did not answer in time when it was asked " +
					"for a connection to idp.test:443"
			outcome.get(LIMIT_SECONDS, TimeUnit.SECONDS).isFailure shouldBe true
		}
	}

	test("a call that is cancelled ends, and blames nobody once the proxy has opened the tunnel") {
		val greeted = CountDownLatch(1)
		val silence = { connection: Socket ->
			connection.getInputStream().read()
			greeted.countDown()
			waitForTheClientToClose(connection)
		}
		FakeTunnelProxy(listOf(null), onTunnel = silence).use { proxy ->
			val call = client(settings(proxy)).newCall(post())
			val outcome = outcomeOf(call)
			greeted.await(LIMIT_SECONDS, TimeUnit.SECONDS) shouldBe true

			call.cancel().shouldBeNull()

			outcome.get(LIMIT_SECONDS, TimeUnit.SECONDS).isFailure shouldBe true
		}
	}

	test("a call that is cancelled blames a proxy no connection to has come about yet") {
		val asked = CountDownLatch(1)
		val given = CountDownLatch(1)
		mockkObject(SystemDefaultDnsResolver.INSTANCE)
		try {
			every { SystemDefaultDnsResolver.INSTANCE.resolve(any(), any()) } answers {
				asked.countDown()
				given.await(LIMIT_SECONDS, TimeUnit.SECONDS)
				throw UnknownHostException(firstArg())
			}
			val call = client(HttpProxyConfig("proxy.test", 3128)).newCall(post())
			val outcome = outcomeOf(call)
			asked.await(LIMIT_SECONDS, TimeUnit.SECONDS) shouldBe true

			val blamed = call.cancel().shouldNotBeNull()

			blamed.message shouldBe
					"The proxy proxy.test:3128 could not be reached: no connection to it came about in time"
			given.countDown()
			outcome.get(LIMIT_SECONDS, TimeUnit.SECONDS).isFailure shouldBe true
		} finally {
			given.countDown()
			unmockkObject(SystemDefaultDnsResolver.INSTANCE)
		}
	}

	test("a call that is cancelled before it was sent sends nothing and blames nobody") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			val call = client(settings(proxy)).newCall(post())

			call.cancel().shouldBeNull()
			runCatching { call.answer() }.isFailure shouldBe true

			linesAt(proxy) shouldNotContain "in the tunnel: POST /token?tenant=a%2Fb HTTP/1.1"
		}
	}

	test("takes an answer of the largest size there may be, and gives up a larger one") {
		listOf(MAX_BODY to true, MAX_BODY + 1 to false).forEach { (size, isTaken) ->
			withClue(size) {
				ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
					val sent = CompletableFuture.supplyAsync {
						server.accept().use { connection ->
							runCatching {
								val answer = connection.getOutputStream()
								answer.write("HTTP/1.1 200 OK\r\nContent-Length: $size\r\n\r\n".encodeToByteArray())
								answer.write(ByteArray(size))
								waitForTheClientToClose(connection)
							}
						}
					}
					val call = callWithSmallLimit("http://127.0.0.1:${server.localPort}/keys")

					val outcome = runCatching { call.answer().body.size }

					if (isTaken) outcome.getOrThrow() shouldBe size
					else outcome.exceptionOrNull().shouldBeInstanceOf<IOException>()
						.message shouldBe "The answer is larger than 1 KB"
					sent.get(LIMIT_SECONDS, TimeUnit.SECONDS)
				}
			}
		}
	}

	test("does not read the rest of an answer that is too large, for which it would have to wait") {
		ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
			val sent = CompletableFuture.supplyAsync { server.accept().use { sendUnfinishedAnswer(it) } }
			val call = callWithSmallLimit("http://127.0.0.1:${server.localPort}/keys")

			measureTime {
				shouldThrow<IOException> { call.answer() }.message shouldBe "The answer is larger than 1 KB"
			}.inWholeMilliseconds shouldBeLessThan PATIENCE_MS / 2L

			sent.get(LIMIT_SECONDS, TimeUnit.SECONDS)
		}
	}

	test("a limit for the whole ends a request whose answer comes a byte at a time, and closes its connection") {
		val answers = mapOf(
			"headers" to "HTTP/1.1 200 OK\r\nX-Slow: ",
			"body" to "HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n",
		)
		answers.forEach { (slowPart, beginning) ->
			withClue(slowPart) {
				ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
					val closed = CompletableFuture.supplyAsync { server.accept().use { dripAfter(beginning, it) } }
					val call = client(proxy = null).newCall(get("http://127.0.0.1:${server.localPort}/keys"))

					shouldThrow<SocketTimeoutException> { limited { call.execute(SHORT_MS.milliseconds) } }
						.message shouldBe "The answer was not complete within ${SHORT_MS}ms"

					closed.get(LIMIT_SECONDS, TimeUnit.SECONDS) shouldBe true
				}
			}
		}
	}

	test("a limit for the whole blames a proxy that has not answered by then") {
		FakeTunnelProxy(listOf(null), isSilent = true).use { proxy ->
			val call = client(settings(proxy)).newCall(post())

			shouldThrow<OutboundProxyException> { limited { call.execute(SHORT_MS.milliseconds) } }
				.message shouldBe "The proxy ${proxy.host}:${proxy.port} did not answer in time when it was asked " +
					"for a connection to idp.test:443"
		}
	}

	test("a limit for the whole that is not reached changes neither the answer nor the failure") {
		FakeTunnelProxy(listOf(null)).use { proxy ->
			val limit = PATIENCE_MS.milliseconds

			limited { client(settings(proxy)).newCall(post()).execute(limit) }.body.decodeToString() shouldBe
					client(settings(proxy)).newCall(post()).answer().body.decodeToString()
			shouldThrow<OutboundProxyException> {
				limited { client(settings(proxy)).newCall(post("http://idp.test/token")).execute(limit) }
			}
		}
	}
}) {
	companion object {
		/** What a request asks for. */
		private const val URL = "https://idp.test/token?tenant=a%2Fb"

		/** What no error may repeat. */
		private const val SECRET = "s3cret"

		/** A timeout nothing in these tests reaches, in milliseconds. */
		private const val PATIENCE_MS = 15_000

		/** A timeout for a request that is to run into it, in milliseconds. */
		private const val SHORT_MS = 500
		/** The pause between two bytes of an answer that comes a byte at a time, in milliseconds. */
		private const val DRIP_MS = 20

		/** The most an answer may hold where a test sets that, small because HttpClient logs every byte here. */
		private const val MAX_BODY = 1024

		/** How long a request may take at most. */
		private const val LIMIT_SECONDS = 20L

		/**
		 * Answer on [connection] with [beginning] and then a byte at a time.
		 *
		 * @return Whether the client closed the connection before [PATIENCE_MS] had passed.
		 */
		private fun dripAfter(beginning: String, connection: Socket): Boolean = runCatching {
			val answer = connection.getOutputStream()
			answer.write(beginning.encodeToByteArray())
			repeat(PATIENCE_MS / DRIP_MS) {
				Thread.sleep(DRIP_MS.toLong())
				answer.write('x'.code)
			}
		}.isFailure

		/**
		 * Answer on [connection] with a piece of a body that is larger than [MAX_BODY], and keep back the rest until
		 * the client closes the connection.
		 */
		private fun sendUnfinishedAnswer(connection: Socket) {
			val size = 2 * MAX_BODY
			runCatching {
				val beginning = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${size.toString(16)}\r\n"
				connection.getOutputStream().write(beginning.encodeToByteArray() + ByteArray(size))
				waitForTheClientToClose(connection)
			}
		}

		/** Take what the client sends on [connection] and never answer, until the client closes it. */
		private fun waitForTheClientToClose(connection: Socket) {
			while (connection.getInputStream().read() >= 0) Unit
		}
	}
}
