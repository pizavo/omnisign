package cz.pizavo.omnisign.data.repository

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * A server on the loopback interface that answers each request with [status] and a challenge for each
 * of the schemes [offers] names: `401` as a server asks for a login, or `407` as only a proxy should.
 * A `401` server lets a request through that carries the `Basic` login [credentials].
 *
 * It is reached directly, or stands for a proxy and the server behind it at once when a loader is
 * given it as its proxy. A request in absolute form, `GET http://host/`, is then answered as that
 * server answers, and a `CONNECT` opens a tunnel that goes on under TLS, with a certificate for the
 * host [TUNNEL_HOST]. With [ticketFor] or [proxyCredentials] set, the proxy asks for a login first.
 *
 * It closes each connection after its answer, so a request sent again needs a new connection, and
 * over `https` a new tunnel.
 *
 * @property status The status it challenges with, `401` or `407`.
 * @property offers The schemes its challenges name, in that order.
 * @property credentials The `user:password` that gets [body], or `null` to accept no login.
 * @property proxyCredentials The `user:password` its proxy part asks for, in `Basic`, before it lets a request
 *   through that needs no ticket, or `null` for none.
 * @property body What it answers a request it lets through with.
 * @property proxyLoginsTaken How many requests with [proxyCredentials] its proxy part lets through before it
 *   refuses them, as when the account is locked meanwhile.
 * @property answersInTunnel Whether the server behind a tunnel answers, or closes the connection instead.
 * @property ticketFor The method of the requests its proxy part lets through only with a `Negotiate` token, or
 *   `null` for none. It lets the others through without one, as a proxy does that remembers the client.
 * @property redirects The targets its server redirects, as the request line names them, and where to: a path
 *   behind a tunnel, and a URL otherwise.
 */
class FakeChallengingServer(
	private val status: Int,
	private val offers: List<String>,
	private val credentials: String? = null,
	private val proxyCredentials: String? = null,
	private val body: ByteArray = ByteArray(0),
	private val proxyLoginsTaken: Int = Int.MAX_VALUE,
	private val answersInTunnel: Boolean = true,
	private val ticketFor: String? = null,
	private val redirects: Map<String, String> = emptyMap(),
) : AutoCloseable {

	/** A request it received: its request line and its `Authorization` and `Proxy-Authorization` headers. */
	data class Received(val line: String, val authorization: String?, val proxyAuthorization: String?)

	private val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
	private val received = CopyOnWriteArrayList<Received>()
	private val proxyLogins = AtomicInteger()
	private val tls: SSLContext by lazy { serverTls(TUNNEL_HOST) }

	/** The host the server listens on. */
	val host: String = LOOPBACK

	/** The port the server listens on. */
	val port: Int = socket.localPort

	/** Every request it received, those inside a tunnel included, in the order they came. */
	val requests: List<Received>
		get() = received.toList()

	init {
		thread(isDaemon = true, name = "fake-challenging-server-$port") {
			while (!socket.isClosed) {
				runCatching { socket.accept() }.onSuccess { connection ->
					thread(isDaemon = true, name = "fake-challenging-server-$port-exchange") {
						runCatching { connection.use { serve(it) } }
					}
				}
			}
		}
	}

	/** Answer the request that comes on [connection], and for a `CONNECT` the one that comes through the tunnel. */
	private fun serve(connection: Socket) {
		val request = receive(connection) ?: return
		if (ticketFor != null && request.line.startsWith("$ticketFor ")) {
			if (request.proxyAuthorization?.startsWith("Negotiate ") != true) {
				return challenge(connection, PROXY_ASKS, listOf("Negotiate"))
			}
		} else if (proxyCredentials != null && !takesProxyLogin(request, proxyCredentials)) {
			return challenge(connection, PROXY_ASKS, listOf("Basic realm=\"proxy\""))
		}
		if (!request.line.startsWith("CONNECT ")) return answer(connection, request)
		send(connection, "HTTP/1.1 200 Connection established\r\n\r\n")
		val tunnel = tls.socketFactory.createSocket(connection, LOOPBACK, connection.port, true) as SSLSocket
		tunnel.useClientMode = false
		tunnel.use { secure -> receive(secure)?.takeIf { answersInTunnel }?.let { answer(secure, it) } }
	}

	/** Whether [request] carries the proxy login [login] and the proxy still takes it. */
	private fun takesProxyLogin(request: Received, login: String): Boolean =
		request.proxyAuthorization == basic(login) && proxyLogins.incrementAndGet() <= proxyLoginsTaken

	/**
	 * Answer [request] on [connection] as the server: with a redirect where [redirects] has one, with [body] for the
	 * right login, and otherwise with a challenge.
	 */
	private fun answer(connection: Socket, request: Received) {
		val location = redirects[request.line.split(' ')[1]]
		if (location != null) {
			send(
				connection,
				"HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
			)
		} else if (status != PROXY_ASKS && credentials != null && request.authorization == basic(credentials)) {
			send(connection, "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n", body)
		} else {
			challenge(connection, status, offers)
		}
	}

	/** Answer on [connection] with [code] and a challenge for each of [schemes]. */
	private fun challenge(connection: Socket, code: Int, schemes: List<String>) {
		val header = if (code == PROXY_ASKS) "Proxy-Authenticate" else "WWW-Authenticate"
		val challenges = schemes.joinToString("") { "$header: $it\r\n" }
		send(connection, "HTTP/1.1 $code Login required\r\n${challenges}Content-Length: 0\r\nConnection: close\r\n\r\n")
	}

	/** Send [head] and then [content] on [connection]. */
	private fun send(connection: Socket, head: String, content: ByteArray = ByteArray(0)) {
		connection.getOutputStream().run {
			write(head.encodeToByteArray())
			write(content)
			flush()
		}
	}

	/** Read and record a request from [connection], its body included, or give `null` when none comes. */
	private fun receive(connection: Socket): Received? {
		val input = connection.getInputStream()
		val line = readLine(input) ?: return null
		val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }
			.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
		headers["content-length"]?.toIntOrNull()?.let { input.readNBytes(it) }
		return Received(line, headers["authorization"], headers["proxy-authorization"]).also { received += it }
	}

	/** Read a line ended by CRLF from [input], without its end, or `null` at the end of the stream. */
	private fun readLine(input: InputStream): String? {
		val line = StringBuilder()
		while (true) {
			val next = input.read()
			if (next < 0) return line.takeIf { it.isNotEmpty() }?.toString()
			if (next == '\n'.code) return line.toString().removeSuffix("\r")
			line.append(next.toChar())
		}
	}

	override fun close() {
		socket.close()
	}

	companion object {
		/** The host name the certificate behind a tunnel is made for. */
		const val TUNNEL_HOST = "tsa.example"

		/** The address the server listens on. */
		private const val LOOPBACK = "127.0.0.1"

		/** How many connections may wait to be accepted. */
		private const val BACKLOG = 50

		/** The status a proxy asks for a login with. */
		private const val PROXY_ASKS = 407

		/** The password of the key store that holds the key of the tunnel's certificate. */
		private val KEY_PASSWORD = "tunnel".toCharArray()

		/** The header value of a `Basic` login with [login], a `user:password`. */
		fun basic(login: String): String = "Basic ${Base64.encode(login.encodeToByteArray())}"

		/** The TLS set-up of the server [host] behind a tunnel, with a self-signed certificate made for it. */
		fun serverTls(host: String): SSLContext {
			val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
			val now = Clock.System.now()
			val name = X500Name("CN=$host")
			val certificate = JcaX509v3CertificateBuilder(
				name,
				BigInteger.ONE,
				Date.from((now - 1.days).toJavaInstant()),
				Date.from((now + 1.days).toJavaInstant()),
				name,
				keyPair.public,
			).build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private))
			val keyStore = KeyStore.getInstance("PKCS12").apply {
				load(null, null)
				setKeyEntry(
					"server",
					keyPair.private,
					KEY_PASSWORD,
					arrayOf(JcaX509CertificateConverter().getCertificate(certificate)),
				)
			}
			val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
				.apply { init(keyStore, KEY_PASSWORD) }
			return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
		}
	}
}
